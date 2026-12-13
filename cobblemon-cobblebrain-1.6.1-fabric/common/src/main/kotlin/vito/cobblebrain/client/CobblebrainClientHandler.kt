package vito.cobblebrain.client

import net.minecraft.client.KeyMapping

object CobblebrainClientCommon {
    var openConfigScreen: (() -> Unit)? = null
    fun openConfig() {
        openConfigScreen?.invoke()
    }

    // Injected by loader runtime (Fabric / NeoForge)
    var sendToServer: ((String, String) -> Unit)? = null
    var sendBackgroundToServer: ((String, String) -> Unit)? = null
    var activeRequestId: String = ""
    var activeBackgroundRequestId: String = ""
    var callTeamAction: ((String) -> Unit)? = null
    var sendNicknameToServer: ((String) -> Unit)? = null
    var sendInteractionRadiusToServer: ((Double) -> Unit)? = null
    var sendChatListenDistanceToServer: ((Int) -> Unit)? = null
    var sendDialogueTriggersToServer: ((Boolean, Boolean) -> Unit)? = null
    var sendMaxInteractionSavesToServer: ((Int) -> Unit)? = null
    var sendOfflineSettingsToServer: ((Boolean, Boolean) -> Unit)? = null
    var requestPersonalityList: (() -> Unit)? = null
    var requestPokemonMemories: ((String) -> Unit)? = null
    var savePersonality: ((String, String, String) -> Unit)? = null
    var deletePersonality: ((String) -> Unit)? = null
    var sendRequestPromptWithMemory: ((String) -> Unit)? = null
    var sendVoiceInputToServer: ((String) -> Unit)? = null
    var startVoiceRecording: (() -> Boolean)? = null
    var stopVoiceRecording: (() -> Unit)? = null
    var isVoiceRecording: Boolean = false
    var isMcmtiInstalled: (() -> Boolean) = { false }

    var onPersonalityListReceived: ((String) -> Unit)? = null
    var onPokemonMemoriesReceived: ((String, String) -> Unit)? = { uuid, json ->
        val mc = net.minecraft.client.Minecraft.getInstance()
        val screen = mc.screen
        if (screen is PersonalityEditScreen) {
            screen.onMemoriesLoaded(uuid, json)
        } else if (screen is PersonalityListScreen) {
            screen.onMemoriesReceived(uuid, json)
        }
    }
    
    // HUD Quests
    var currentQuestsJson: String = "[]"
    
    var keyUp: KeyMapping? = null
    var keyDown: KeyMapping? = null
    var keyExecute: KeyMapping? = null
    var keyScroll: KeyMapping? = null
    var keyToggle: KeyMapping? = null
    var keyMode: KeyMapping? = null
    var keyPing: KeyMapping? = null
    var keyVoice: KeyMapping? = null
    var keyDebug: KeyMapping? = null

    fun onQuestsSynced(json: String) {
        currentQuestsJson = json
    }

    fun onPromptReceived(prompt: String, requestId: String = "") {
        activeRequestId = requestId
        if (prompt == "OPEN_CONFIG_SCREEN") {
            openConfig()
            return
        }

        if (vito.cobblebrain.config.SyncedConfig.enableAiMemoryRetrieval && prompt.contains("[CANDIDATE_MEMORIES]") && !prompt.contains("[SPONTANEOUS POKÉMON CONVERSATION]")) {
            val playerMessage = if (prompt.contains("[PLAYER_MESSAGE]")) {
                prompt.substringAfter("[PLAYER_MESSAGE]").substringBefore("[").trim()
            } else {
                prompt.lines().lastOrNull { it.isNotBlank() } ?: ""
            }

            val candidateMemories = mutableListOf<String>()
            if (prompt.contains("[CANDIDATE_MEMORIES]")) {
                val block = prompt.substringAfter("[CANDIDATE_MEMORIES]").substringBefore("[/CANDIDATE_MEMORIES]")
                block.lines().forEach { line ->
                    val trimmed = line.trim()
                    if (trimmed.isNotBlank() && !trimmed.startsWith("PLAYER_MESSAGE:")) {
                        // Remove line number prefix if present (e.g., "1. ")
                        val text = trimmed.replaceFirst(Regex("^\\d+\\.\\s*"), "")
                        candidateMemories.add(text)
                    }
                }
            }

            AIClientHandler.executeMemoryRetrieval(playerMessage, candidateMemories).thenAccept { result ->
                val memoryToSend = if (result.isBlank()) "NO_MEMORY" else result
                sendRequestPromptWithMemory?.invoke(memoryToSend)
            }.exceptionally { e ->
                e.printStackTrace()
                // Fallback to NO_MEMORY prompt execution
                sendRequestPromptWithMemory?.invoke("NO_MEMORY")
                null
            }
            return
        }

        // Standard AI pipeline (when prompt is rebuilt with RELEVANT MEMORIES or retrieval is disabled)
        AIClientHandler.sendPrompt(prompt, requestId).exceptionally { e ->
            e.printStackTrace()
            null
        }
    }

    fun onSummaryPromptReceived(contextData: String, requestId: String = "") {
        activeRequestId = requestId
        AIClientHandler.sendSummaryPrompt(contextData, requestId)
    }

    fun onBackgroundPromptReceived(prompt: String, requestId: String = "") {
        activeBackgroundRequestId = requestId
        AIClientHandler.sendBackgroundPrompt(prompt).thenAccept { response ->
            sendBackgroundToServer?.invoke(response, requestId)
        }.exceptionally { e ->
            println("[CobbleBrain AI Client] Background prompt execution failed: ${e.message}")
            null
        }
    }

    fun onCooldownsSynced(buff: Long, repair: Long, shift: Long, debuff: Long, teleport: Long = 0L) {
        HudSystem.updateCooldowns(buff, repair, shift, debuff, teleport)
    }
}