package vito.cobblebrain.social

import com.cobblemon.mod.common.api.events.battles.BattleFledEvent
import com.cobblemon.mod.common.api.events.battles.BattleStartedEvent
import com.cobblemon.mod.common.api.events.battles.BattleVictoryEvent
import com.cobblemon.mod.common.api.events.pokemon.PokemonSentEvent
import com.cobblemon.mod.common.battles.BattleRegistry
import com.cobblemon.mod.common.entity.pokemon.PokemonEntity
import com.cobblemon.mod.common.Cobblemon
import com.cobblemon.mod.common.CobblemonItems
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import kotlin.random.Random
import com.cobblemon.mod.common.pokemon.Pokemon
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import net.minecraft.ChatFormatting
import net.minecraft.core.particles.ParticleTypes
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.network.chat.Component
import net.minecraft.sounds.SoundEvent
import net.minecraft.server.level.ServerLevel
import net.minecraft.sounds.SoundSource
import net.minecraft.resources.ResourceLocation
import net.minecraft.sounds.SoundEvents
import net.minecraft.world.damagesource.DamageSource
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.EntityType
import net.minecraft.world.entity.LivingEntity
import net.minecraft.world.entity.Mob
import net.minecraft.world.entity.decoration.ArmorStand
import net.minecraft.world.entity.item.ItemEntity
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.level.levelgen.Heightmap
import net.minecraft.world.phys.Vec3
import vito.cobblebrain.social.CobblebrainWorldSave.adjustKarma
import vito.cobblebrain.social.CobblebrainWorldSave.adjustKillCount
import vito.cobblebrain.config.ConfigHandler.config
import net.minecraft.core.BlockPos
import net.minecraft.world.level.block.Blocks
import vito.cobblebrain.currentServer
import vito.cobblebrain.sensors.CommandState
import vito.cobblebrain.sensors.WorldContext
import vito.cobblebrain.sensors.collectWorldContext
import vito.cobblebrain.sensors.isPasturedPokemonEntity
import vito.cobblebrain.sensors.isTrulyWildPokemonEntity
import vito.cobblebrain.sensors.parseCommand
import java.lang.Math.toDegrees
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.atan2

object PlayerTopicState {
    private val topics = mutableMapOf<UUID, String>()

    fun get(playerId: UUID): String? {
        return topics[playerId]
    }

    fun set(playerId: UUID, topic: String) {
        topics[playerId] = topic
    }
}

object PlayerConversationState {
    private val lastInteraction = mutableMapOf<UUID, Long>()

    fun update(playerId: UUID, tick: Long) {
        lastInteraction[playerId] = tick
    }

    fun get(playerId: UUID): Long? {
        return lastInteraction[playerId]
    }
}

object DialogueSystem {
    val justSentMessage: MutableMap<UUID, Boolean> = ConcurrentHashMap()
    val lastPlayerMessage: MutableMap<UUID, String> = ConcurrentHashMap()
    private val lastResponseContent = mutableMapOf<UUID, String>()
    private val pendingBarrelRemovals = mutableMapOf<net.minecraft.core.GlobalPos, Long>() // Pos -> Tick when marked
    private val pendingQuestNote = mutableMapOf<UUID, String>()
    private val isWaitingForQuestResponse = mutableMapOf<UUID, Boolean>()
    private val pendingInterruption = mutableMapOf<UUID, Boolean>()
    private val questResponseTimeout = mutableMapOf<UUID, Long>() // Player -> Timeout tick
    private val serverLastInteractions = ConcurrentHashMap<UUID, MutableList<String>>()
    // Stores (Pokémon, moreText) so we can rebuild a prompt for a player after memory search
    private val lastPromptContext = ConcurrentHashMap<UUID, Pair<List<Pokemon>, String>>()

    val scheduledMessages: MutableMap<UUID, MutableList<ScheduledMessage>> = ConcurrentHashMap()
    val messagesSinceLastRecap = ConcurrentHashMap<UUID, Int>()
    private val sessionPromptCounts = ConcurrentHashMap<UUID, Int>()
    private val recentMemoryTurns = ConcurrentHashMap<UUID, ArrayDeque<MutableSet<String>>>()

    private fun shouldIncludeSessionRecap(playerUuid: UUID, incrementCounter: Boolean): Boolean {
        val count = sessionPromptCounts.getOrDefault(playerUuid, 0)
        val shouldInclude = count == 0 || count % 10 == 0
        if (incrementCounter) {
            sessionPromptCounts[playerUuid] = count + 1
        }
        return shouldInclude
    }

    private fun advanceRecentMemoryTurn(playerUuid: UUID) {
        val limit = PlayerNicknameManager.getMaxInteractionSaves(playerUuid)
        synchronized(recentMemoryTurns) {
            if (limit <= 0) {
                recentMemoryTurns.remove(playerUuid)
                return
            }
            val turns = recentMemoryTurns.getOrPut(playerUuid) { ArrayDeque() }
            turns.addLast(mutableSetOf())
            while (turns.size > limit) {
                turns.removeFirst()
            }
        }
    }

    private fun recordRecentMemoryKey(playerUuid: UUID, pokemonUuid: UUID, memoryText: String) {
        val limit = PlayerNicknameManager.getMaxInteractionSaves(playerUuid)
        synchronized(recentMemoryTurns) {
            if (limit <= 0) {
                recentMemoryTurns.remove(playerUuid)
                return
            }
            val turns = recentMemoryTurns.getOrPut(playerUuid) { ArrayDeque() }
            if (turns.isEmpty()) {
                turns.addLast(mutableSetOf())
            }
            turns.last().add("$pokemonUuid|$memoryText")
            while (turns.size > limit) {
                turns.removeFirst()
            }
        }
    }

    private fun getRecentMemoryKeys(playerUuid: UUID): Set<String> {
        val limit = PlayerNicknameManager.getMaxInteractionSaves(playerUuid)
        if (limit <= 0) return emptySet()
        synchronized(recentMemoryTurns) {
            val turns = recentMemoryTurns[playerUuid] ?: return emptySet()
            return turns.takeLast(limit).flatten().toSet()
        }
    }

    private val pokemonAliasMap =
        mutableMapOf<UUID, MutableMap<String, UUID>>()
    // playerUUID -> (alias -> pokemonUUID)

    private val reversePokemonAliasMap =
        mutableMapOf<UUID, MutableMap<UUID, String>>()
    // playerUUID -> (pokemonUUID -> alias)

    data class ScheduledMessage(
        val player: ServerPlayer,
        val text: String,
        val sendAtTick: Long,
        val speaker: Pokemon? = null,
        val pitchMod: Float = 0f,
        val targetName: String? = null,
        val preserveDisplayName: Boolean = false,
        val sharedRecipients: List<UUID> = emptyList()
    )

    private data class SharedDialogueContext(
        val speakerUuid: UUID,
        val listenerUuids: Set<UUID>,
        val includedPokemonByOwner: Map<UUID, List<Pokemon>>,
        val aliasesByPokemonUuid: Map<UUID, String>,
        val createdTick: Long
    )
    private val activeSharedDialogues = ConcurrentHashMap<UUID, SharedDialogueContext>()

    fun isSharedMultiplayerDialogueActive(speaker: ServerPlayer? = null): Boolean {
        if (!config.experimentalSharedPokemonDialogue ||
            !config.optimizedMode ||
            config.allowCustomClientPrompt ||
            config.allowClientPersonalityEditing
        ) return false
        if (speaker != null && OfflinePlayers.isOffline(speaker.uuid)) return false
        return true
    }

    private const val MAX_PASTURE_POKEMON_IN_PROMPT = 7
    private val recentPastureParticipants = ConcurrentHashMap<UUID, MutableMap<UUID, Long>>()

    private fun markPastureParticipant(playerUuid: UUID, pokemonUuid: UUID, currentTick: Long) {
        val map = recentPastureParticipants.computeIfAbsent(playerUuid) { ConcurrentHashMap() }
        map.entries.removeIf { it.value <= currentTick }
        map[pokemonUuid] = currentTick + 1200L // 60 seconds continuity window
    }

    data class TemporaryFeedback(
        val text: String,
        var remainingUses: Int = 3
    )

    private val temporaryFeedback =
        mutableMapOf<UUID, MutableList<TemporaryFeedback>>()

    fun addFeedback(
        player: ServerPlayer,
        feedback: String
    ) {
        temporaryFeedback
            .getOrPut(player.uuid) { mutableListOf() }
            .add(
                TemporaryFeedback(feedback)
            )
    }

    // Social gaze tracking state (isolated per player for multiplayer)
    private data class SocialGazeState(
        val speaker: Pokemon,
        val target: LivingEntity?,
        val untilTick: Long,
        val viewers: List<Pokemon>
    )
    private val socialGazeByPlayer = ConcurrentHashMap<UUID, SocialGazeState>()
    private val playerSleepingState = mutableMapOf<UUID, Boolean>()
 
    // Tracks the last moment each player triggered the logic
    private val lastPrompt: MutableMap<UUID, Long> = ConcurrentHashMap()

    private fun giveQuestXp(player: ServerPlayer, quest: JsonObject, battleTargetLevel: Int = 0) {
        val type = quest.get("type")?.asString ?: return
        val xp = when (type) {
            "ITEM" -> {
                val amount = quest.get("amount")?.asInt ?: 1
                amount * 2
            }
            "BATTLE" -> {
                val level = if (battleTargetLevel > 0) battleTargetLevel else 20
                (level * 10).coerceAtMost(300)
            }
            "TREASURE" -> {
                val dist = quest.get("requiredDistance")?.asDouble ?: 1000.0
                (dist / 10.0).toInt()
            }
            "ADVICE" -> 150
            else -> 50
        }
        
        player.giveExperiencePoints(xp)
        player.sendSystemMessage(
            Component.translatable("cobblebrain.quest.xp_reward", xp)
                .withStyle(ChatFormatting.AQUA, ChatFormatting.ITALIC)
        )
    }

    // Tracks current voice pitch of each active Pokémon
    private val pokemonPitchMap = mutableMapOf<UUID, Float>()

    private val bubbleProgress = mutableMapOf<UUID, Int>()          // standUuid -> revealed chars
    private val bubbleText = mutableMapOf<UUID, String>()           // standUuid -> full text
    private val bubbleSpeed = mutableMapOf<UUID, Int>()             // standUuid -> chars per tick
    private val bubbleLevelMap = mutableMapOf<UUID, ServerLevel>()   // standUuid -> ServerLevel dimension
    val notifiedPersonalityThisSession = ConcurrentHashMap<UUID, MutableSet<UUID>>()

    fun onPlayerJoin(player: ServerPlayer) {
        isWaitingForQuestResponse[player.uuid] = false
        pendingInterruption[player.uuid] = false
        if (config.forceOfflineMode) {
            OfflinePlayers.offlineMode[player.uuid] = true
        } else {
            OfflinePlayers.offlineMode[player.uuid] = false
            OfflinePlayers.offlineTalkMode[player.uuid] = false
        }
        if (config.disableWelcomeMessage) {
            return
        }

        val shouldSuppressTranslatorGuide = try {
            val config = vito.cobblebrain.config.ClientConfigHandler.clientConfig
            !config.seenMigrationNotice140
        } catch (_: Throwable) {
            false
        }

        val welcomeMsg = Component.translatable("cobblebrain.welcome.title")
            .withStyle(ChatFormatting.YELLOW)
            .append(Component.translatable("cobblebrain.welcome.line1").withStyle(ChatFormatting.YELLOW))
            .append(Component.translatable("cobblebrain.welcome.line1_cmd").withStyle(ChatFormatting.AQUA))
            .append(Component.translatable("cobblebrain.welcome.line1_end").withStyle(ChatFormatting.YELLOW))
            .append(Component.translatable("cobblebrain.welcome.line2").withStyle(ChatFormatting.YELLOW))
            .append(Component.translatable("cobblebrain.welcome.line2_cmd").withStyle(ChatFormatting.AQUA))
            .append(Component.translatable("cobblebrain.welcome.line2_end").withStyle(ChatFormatting.YELLOW))
            .append(Component.translatable("cobblebrain.welcome.line3").withStyle(ChatFormatting.YELLOW))
            .append(Component.translatable("cobblebrain.welcome.line3_key").withStyle(ChatFormatting.AQUA))
            .append(Component.translatable("cobblebrain.welcome.line3_end").withStyle(ChatFormatting.YELLOW))

        if (config.forceOfflineMode) {
            welcomeMsg.append(Component.translatable("cobblebrain.welcome.force_offline").withStyle(ChatFormatting.YELLOW))
        } else if (!shouldSuppressTranslatorGuide) {
            welcomeMsg.append(Component.translatable("cobblebrain.welcome.line4").withStyle(ChatFormatting.YELLOW))
                .append(Component.translatable("cobblebrain.welcome.line4_option").withStyle(ChatFormatting.AQUA))
                .append(Component.translatable("cobblebrain.welcome.line4_mid").withStyle(ChatFormatting.YELLOW))
                .append(Component.translatable("cobblebrain.welcome.line4_item").withStyle(ChatFormatting.AQUA))
                .append(Component.translatable("cobblebrain.welcome.line4_end").withStyle(ChatFormatting.YELLOW))
        }

        player.sendSystemMessage(welcomeMsg)
    }

    fun clearPlayerState(playerUuid: UUID) {
        justSentMessage.remove(playerUuid)
        lastPlayerMessage.remove(playerUuid)
        lastResponseContent.remove(playerUuid)
        pendingQuestNote.remove(playerUuid)
        isWaitingForQuestResponse.remove(playerUuid)
        pendingInterruption.remove(playerUuid)
        questResponseTimeout.remove(playerUuid)
        serverLastInteractions.remove(playerUuid)
        lastPromptContext.remove(playerUuid)
        scheduledMessages.remove(playerUuid)
        pokemonAliasMap.remove(playerUuid)
        reversePokemonAliasMap.remove(playerUuid)
        temporaryFeedback.remove(playerUuid)
        playerSleepingState.remove(playerUuid)
        lastPrompt.remove(playerUuid)
        messagesSinceLastRecap.remove(playerUuid)
        sessionPromptCounts.remove(playerUuid)
        synchronized(recentMemoryTurns) { recentMemoryTurns.remove(playerUuid) }
        notifiedPersonalityThisSession.remove(playerUuid)
    }

    fun clearAll() {
        justSentMessage.clear()
        lastPlayerMessage.clear()
        lastResponseContent.clear()
        pendingBarrelRemovals.clear()
        pendingQuestNote.clear()
        isWaitingForQuestResponse.clear()
        pendingInterruption.clear()
        questResponseTimeout.clear()
        serverLastInteractions.clear()
        lastPromptContext.clear()
        scheduledMessages.clear()
        messagesSinceLastRecap.clear()
        sessionPromptCounts.clear()
        synchronized(recentMemoryTurns) { recentMemoryTurns.clear() }
        notifiedPersonalityThisSession.clear()
        pokemonAliasMap.clear()
        reversePokemonAliasMap.clear()
        temporaryFeedback.clear()
        playerSleepingState.clear()
        lastPrompt.clear()
        pokemonPitchMap.clear()
        bubbleProgress.clear()
        bubbleText.clear()
        bubbleSpeed.clear()
        bubbleLevelMap.clear()
        bubbleStands.clear()
        bubbleUntilTick.clear()
        secondaryBubbleStands.clear()
        secondaryBubbleLevelMap.clear()
        secondaryBubbleState.clear()
        guaranteedCatchPokemon.clear()
        guaranteedCatchByPokemonUuid.clear()
        activeWildAttentions.clear()
        recentPastureParticipants.clear()
        CobblebrainWorldSave.followers.clear()
        socialGazeByPlayer.clear()
        activeSharedDialogues.clear()
    }

    fun onChat(sender: ServerPlayer, rawContent: String) {
        lastPlayerMessage[sender.uuid] = rawContent
        MusicManager.recordPlayerChatMessage(sender.uuid, rawContent)
        if (!config.listenToChat) return

        // When experimental shared dialogue is active, listeners whose active Pokémon join sender's conversation
        // will receive the shared dialogue + parallel Stage 2 instead of launching a competing Stage 1 call.
        val coveredListenerUuids: Set<UUID> = if (isSharedMultiplayerDialogueActive(sender)) {
            val senderCtx = collectWorldContext(sender)
            selectSharedOtherTrainerPokemon(sender, senderCtx.nearbyOtherPlayerPokemonEntities, rawContent)
                .mapNotNull { it.pokemon.getOwnerUUID() }
                .toSet()
        } else {
            emptySet()
        }

        sender.server.playerList.players.forEach { player ->
            if (player == sender) {
                val conteudo = """
            [CHAT MESSAGE]
            ${sender.name.string} (OWNER OF THIS TEAM) said to their Pokémon team:
            "$rawContent"
            """.trimIndent()
                onPlayerChat(player, conteudo)
            } else if (player.uuid !in coveredListenerUuids) {
                val listenDist = PlayerNicknameManager.getChatListenDistance(player.uuid)
                if (listenDist > 0 &&
                    player.level() == sender.level() &&
                    player.distanceTo(sender) <= listenDist.toDouble()
                ) {
                    val conteudo = """
            [CHAT MESSAGE]
            ${sender.name.string} (EXTERNAL PLAYER) said nearby:
            "$rawContent"

            IMPORTANT:
            - The Pokémon team belongs to ${player.name.string}
            - ${sender.name.string} is NOT the owner of this team
            - Treat ${sender.name.string} as another nearby person
            """.trimIndent()
                    onPlayerChat(player, conteudo)
                }
            }
        }
    }

    fun onDamage(entity: LivingEntity, source: DamageSource, amount: Float, newHealth: Float) {
        // Record damage events in RecentEventsSystem
        val attacker = source.entity
        val attackerName = attacker?.type?.descriptionId?.substringAfterLast(".") ?: source.msgId
        when (entity) {
            is ServerPlayer -> {
                val ativos = PokemonQuery.findActivePokemon(entity)
                ativos.forEach { p ->
                    RecentEventsSystem.recordEvent(
                        p.uuid,
                        RecentEventsSystem.DamageEvent(
                            targetName = entity.name.string,
                            attackerType = attackerName,
                            timestamp = System.currentTimeMillis()
                        )
                    )
                }

                if (OfflinePlayers.isOffline(entity.uuid)) return
                if (ativos.isEmpty()) return

                val now = System.currentTimeMillis()
                val last = lastPrompt[entity.uuid] ?: 0L
                if (now - last >= 22000 && PlayerNicknameManager.isDialogueOnDamageEnabled(entity.uuid)) {
                    // Clears only this player's queue
                    scheduledMessages[entity.uuid]?.clear()

                    lastPrompt[entity.uuid] = now
                    val cause = source.msgId
                    println("IMPORTANT: I took $amount of damage from $cause. Final health: $newHealth")
                    val prompt = buildPrompt(
                        entity,
                        ativos,
                        "IMPORTANT: I took $amount of damage from $cause. Final health: $newHealth"
                    )
                    sendToPlayer?.invoke(entity, prompt)
                }
            }

            is PokemonEntity -> {
                if (newHealth <= 0f) {
                    discardSecondaryBubble(entity.uuid)
                    discardSecondaryBubble(entity.pokemon.uuid)
                }
                val targetName = entity.pokemon.nickname?.string ?: entity.pokemon.species.name
                RecentEventsSystem.recordEvent(
                    entity.pokemon.uuid,
                    RecentEventsSystem.DamageEvent(
                        targetName = targetName,
                        attackerType = attackerName,
                        timestamp = System.currentTimeMillis()
                    )
                )

                val ownerUuid = entity.pokemon.getOwnerUUID()
                if (ownerUuid == null && attacker is LivingEntity) {
                    CommandState.recordPhysicalAttack(entity.uuid, attacker.uuid)
                }

                if (ownerUuid != null && PlayerNicknameManager.isDialogueOnDamageEnabled(ownerUuid)) {
                    if (OfflinePlayers.isOffline(ownerUuid)) return
                    val server = entity.server ?: return
                    val owner: ServerPlayer? = server.playerList.getPlayer(ownerUuid)

                    if (owner != null) {
                        val ativos = PokemonQuery.findActivePokemon(owner)
                        if (ativos.isEmpty()) return

                        val now = System.currentTimeMillis()
                        val last = lastPrompt[owner.uuid] ?: 0L
                        if (now - last >= 22000) {
                            // Clears only this player's queue
                            scheduledMessages[owner.uuid]?.clear()

                            lastPrompt[owner.uuid] = now
                            val cause = source.msgId
                            val pokemonNickname = entity.pokemon.nickname?.string
                            val pokemonSpecies = entity.pokemon.species.name
                            val pokemonName =
                                if (pokemonNickname.isNullOrBlank()) pokemonSpecies else pokemonNickname
                            println("My Pokémon $pokemonName took $amount of damage from $cause.")
                            val prompt = buildPrompt(
                                owner,
                                ativos,
                                "My Pokémon $pokemonName took $amount of damage from $cause."
                            )
                            sendToPlayer?.invoke(owner, prompt)
                        }
                    }
                }
            }
        }
    }

    fun onServerTick(server: MinecraftServer) {
        flushScheduledMessages(server)
        tickBubbles(server)
        tickSecondaryBubbles(server)
        StoryTimerSystem.tick(server)
        AmbientReactionManager.tick(server)
        MusicManager.tick(server)

        maintainLookAt(server)
        tickWildAttention(server)

        if (server.tickCount % 240 == 0) {
            for (player in server.playerList.players) {

                runSocialTick(player)

                if (
                    OfflinePlayers.offlineMode[player.uuid] == true &&
                    OfflinePlayers.offlineTalkMode[player.uuid] == true
                ) {
                    OfflineEventHandler.tick(player)
                }
            }
        }

        // Cleanup used barrels
        val it = pendingBarrelRemovals.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            val pos = entry.key
            val targetTick = entry.value
            
            if (server.tickCount >= targetTick) {
                val level = server.getLevel(pos.dimension()) ?: server.overworld()
                val blockPos = pos.pos()
                if (level.getBlockState(blockPos).`is`(Blocks.BARREL)) {
                    (level.getBlockEntity(blockPos) as? net.minecraft.world.level.block.entity.BarrelBlockEntity)?.clearContent()
                    level.setBlock(blockPos, Blocks.AIR.defaultBlockState(), 3)
                    // Smoke particles on despawn
                    level.sendParticles(
                        ParticleTypes.LARGE_SMOKE,
                        blockPos.x + 0.5, blockPos.y + 0.5, blockPos.z + 0.5,
                        10, 0.2, 0.2, 0.2, 0.05
                    )
                }
                it.remove()
            }
        }

        for (player in server.playerList.players) {
            val activeQuests = CobblebrainWorldSave.getActiveQuests(player)
            for (quest in activeQuests) {
                handleQuestTick(player, quest)
            }
        }

        if (server.tickCount % 40 == 0) {
            validateItemQuests(server)
            for (player in server.playerList.players) {
                syncQuests?.invoke(player)
            }
        }

        // Cleanup stale quest response states (30s timeout)
        val currentTick = server.tickCount.toLong()
        val playersWaiting = isWaitingForQuestResponse.keys.toList()
        for (playerUuid in playersWaiting) {
            if (isWaitingForQuestResponse[playerUuid] == true) {
                val timeout = questResponseTimeout[playerUuid] ?: 0L
                if (currentTick >= timeout) {
                    isWaitingForQuestResponse[playerUuid] = false
                    pendingInterruption[playerUuid] = false
                }
            }
        }

        // Check for players starting to sleep (every 20 ticks = 1 second)
        if (server.tickCount % 20 == 0) {
            for (player in server.playerList.players) {
                val isSleeping = player.isSleeping
                val wasSleeping = playerSleepingState.getOrDefault(player.uuid, false)
                if (isSleeping && !wasSleeping) {
                    val ativos = PokemonQuery.findActivePokemon(player)
                    ativos.forEach { p ->
                        RecentEventsSystem.recordEvent(
                            p.uuid,
                            RecentEventsSystem.PlayerSleepEvent(
                                timestamp = System.currentTimeMillis()
                            )
                        )
                    }
                }
                playerSleepingState[player.uuid] = isSleeping
            }
        }
    }

    // Networking bridge (implemented by Fabric / NeoForge)
    var sendToPlayer: ((ServerPlayer, String) -> Unit)? = null
    var sendToPlayerBackground: ((ServerPlayer, String) -> Unit)? = null
    var sendPersonalityList: ((ServerPlayer, String) -> Unit)? = null
    var sendPokemonMemories: ((ServerPlayer, String, String) -> Unit)? = null
    var syncQuests: ((ServerPlayer) -> Unit)? = null
    var sendAIDialogueBoxToPlayer: ((ServerPlayer, vito.cobblebrain.network.CobblebrainPayloads.AIDialogueBoxPayload) -> Unit)? = null
    var sendSetEntityTexture: ((ServerPlayer, vito.cobblebrain.network.CobblebrainPayloads.SetEntityTexturePayload) -> Unit)? = null
    var sendClearEntityTexture: ((ServerPlayer, vito.cobblebrain.network.CobblebrainPayloads.ClearEntityTexturePayload) -> Unit)? = null

    fun broadcastEntityTexture(server: MinecraftServer, entity: Entity, storyId: String, textureName: String) {
        val payload = vito.cobblebrain.network.CobblebrainPayloads.SetEntityTexturePayload(entity.id, storyId, textureName)
        server.playerList.players.forEach { p ->
            sendSetEntityTexture?.invoke(p, payload)
        }
    }

    fun broadcastClearEntityTexture(server: MinecraftServer, entity: Entity) {
        val payload = vito.cobblebrain.network.CobblebrainPayloads.ClearEntityTexturePayload(entity.id)
        server.playerList.players.forEach { p ->
            sendClearEntityTexture?.invoke(p, payload)
        }
    }

    private val lastBattleDialogueTime = ConcurrentHashMap<UUID, Long>()

    private fun markBattleQuestStarted(
        player: ServerPlayer,
        enemyPokemon: List<Pokemon>
    ) {
        if (enemyPokemon.isEmpty()) return
        var changed = false
        for (quest in CobblebrainWorldSave.getActiveQuests(player)) {
            if (quest.get("type")?.takeIf { it.isJsonPrimitive }?.asString != "BATTLE") continue
            if (quest.get("battleDefeated")?.takeIf { it.isJsonPrimitive }?.asBoolean == true) continue
            if (quest.get("battleStarted")?.takeIf { it.isJsonPrimitive }?.asBoolean == true) continue

            val targetUuid = quest.get("targetEntityUuid")?.takeIf { it.isJsonPrimitive }?.asString
            val targetSpecies = quest.get("targetSpecies")?.takeIf { it.isJsonPrimitive }?.asString
            val matchesTarget = enemyPokemon.any { enemy ->
                (targetUuid != null && enemy.entity?.uuid?.toString() == targetUuid) ||
                    (targetSpecies != null && enemy.species.name.equals(targetSpecies, ignoreCase = true))
            }
            if (matchesTarget) {
                quest.addProperty("battleStarted", true)
                changed = true
            }
        }
        if (changed) {
            syncQuests?.invoke(player)
        }
    }

    private fun resetBattleQuestStarted(player: ServerPlayer) {
        var changed = false
        for (quest in CobblebrainWorldSave.getActiveQuests(player)) {
            if (quest.get("type")?.takeIf { it.isJsonPrimitive }?.asString != "BATTLE") continue
            if (quest.get("battleDefeated")?.takeIf { it.isJsonPrimitive }?.asBoolean == true) continue
            if (quest.get("battleStarted")?.takeIf { it.isJsonPrimitive }?.asBoolean == true) {
                quest.addProperty("battleStarted", false)
                changed = true
            }
        }
        if (changed) {
            syncQuests?.invoke(player)
        }
    }

    fun onBattleStarted(event: BattleStartedEvent) {
        val battle = event.battle
        val server = battle.players.firstOrNull()?.server ?: return

        server.execute {
            for (battlePlayer in battle.players) {
                val myActor = battle.actors.firstOrNull { it.uuid == battlePlayer.uuid }
                val opponents = battle.actors.filter { it != myActor }
                val enemyPokemon = opponents.flatMap { it.pokemonList }.map { it.originalPokemon }
                markBattleQuestStarted(battlePlayer, enemyPokemon)
                PokemonQuery.findActivePokemon(battlePlayer).forEach { poke ->
                    vito.cobblebrain.sensors.cancelRestForBattle(poke, poke.entity as? Mob, server)
                }
            }

            val ativos = battle.activePokemon.mapNotNull { it.battlePokemon }

            if (ativos.size < 2) {
                return@execute
            }

            val meus = ativos.filter { it.originalPokemon.getOwnerUUID() != null }
            val inimigos = ativos.filter { it.originalPokemon.getOwnerUUID() == null }

            val player = meus.firstOrNull()?.originalPokemon?.let {
                val ownerId = it.getOwnerUUID() ?: return@execute
                server.playerList.getPlayer(ownerId)
            } ?: return@execute

            if (!PlayerNicknameManager.isDialogueOnBattleEnabled(player.uuid)) return@execute
            if (OfflinePlayers.isOffline(player.uuid)) return@execute

            val now = System.currentTimeMillis()
            val lastTime = lastBattleDialogueTime.getOrDefault(player.uuid, 0L)
            if (now - lastTime < 8_000L) return@execute
            lastBattleDialogueTime[player.uuid] = now

            scheduledMessages[player.uuid]?.clear()

            val meusNomes = meus.joinToString(", ") {
                "${it.originalPokemon.species.name} (Lv.${it.originalPokemon.level})"
            }
            val inimigosNomes = inimigos.joinToString(", ") {
                "${it.originalPokemon.species.name} (Lv.${it.originalPokemon.level})"
            }

            val pokemonsTime = PokemonQuery.findActivePokemon(player)

            val prompt = buildPrompt(
                player,
                pokemonsTime,
                "IMPORTANT: ${player.name.string} started a battle with my team[$meusNomes] against [$inimigosNomes]"
            )

            sendToPlayer?.invoke(player, prompt)
        }
    }

    fun onPokemonSent(event: PokemonSentEvent) {
        val pokemon = event.pokemon
        val ownerId = pokemon.getOwnerUUID() ?: return
        val ownerPlayer = pokemon.getOwnerPlayer() ?: return

        // Instantly stop and clear any sleep effect and any remnant of rest as soon as it leaves the pokeball
        vito.cobblebrain.sensors.stopRestAndSleep(pokemon, pokemon.entity as? Mob)

        // Sync cooldowns for player
        vito.cobblebrain.sensors.PokemonCommands.syncCooldowns(ownerPlayer)

        // Migrate wild personality if this Pokemon was recently captured
        CobblebrainWorldSave.migrateWildToPermanent(pokemon)
        
        val battle = BattleRegistry.getBattleByParticipatingPlayerId(ownerId)
        if (battle != null && PlayerNicknameManager.isDialogueOnBattleEnabled(ownerId)) {
            val ownerPlayer = pokemon.getOwnerPlayer() ?: return

            if (OfflinePlayers.isOffline(ownerPlayer.uuid)) return

            val now = System.currentTimeMillis()
            val lastTime = lastBattleDialogueTime.getOrDefault(ownerPlayer.uuid, 0L)
            if (now - lastTime < 8_000L) return
            lastBattleDialogueTime[ownerPlayer.uuid] = now

            scheduledMessages[ownerPlayer.uuid]?.clear()

            val nickname = pokemon.nickname
            val species = pokemon.species.name
            val level = pokemon.level

            val displayName = if (nickname != null) species else nickname ?: species

            val playerNameForPrompt =
                if (ownerPlayer == currentServer?.playerList?.getPlayer(ownerId)) "I"
                else ownerPlayer.name.string

            val ativos = PokemonQuery.findActivePokemon(ownerPlayer)

            val prompt = buildPrompt(
                ownerPlayer,
                ativos,
                "IMPORTANT: During the battle, $playerNameForPrompt sent $displayName (Lv.$level) to fight!"
            )

            sendToPlayer?.invoke(ownerPlayer, prompt)
        }
    }

    fun onBattleFled(event: BattleFledEvent) {
        val actor = event.player
        val uuids = actor.getPlayerUUIDs()

        if (uuids.isEmpty()) return

        val server = currentServer ?: return
        uuids.forEach { uuid ->
            server.playerList.getPlayer(uuid)?.let { resetBattleQuestStarted(it) }
        }

        val battle = event.battle
        val opponents = battle.actors.filter { it != actor }
        val opponentName = opponents.joinToString(", ") { it.getName().string }
        val isWild = opponents.all { false }

        uuids.forEach { uuid ->
            val player = server.playerList.getPlayer(uuid) ?: return@forEach

            val ativos = PokemonQuery.findActivePokemon(player)
            ativos.forEach { p ->
                RecentEventsSystem.recordEvent(
                    p.uuid,
                    RecentEventsSystem.BattleEvent(
                        opponent = opponentName,
                        result = "fled",
                        isWild = isWild,
                        timestamp = System.currentTimeMillis()
                    )
                )
            }

            if (!PlayerNicknameManager.isDialogueOnBattleEnabled(player.uuid)) return@forEach
            if (OfflinePlayers.isOffline(player.uuid)) return@forEach

            lastBattleDialogueTime[player.uuid] = System.currentTimeMillis()
            scheduledMessages[player.uuid]?.clear()

            val prompt = buildPrompt(
                player,
                ativos,
                "IMPORTANT: ${player.name.string} run away from the battle"
            )

            sendToPlayer?.invoke(player, prompt)
        }
    }

    private fun bringQuestGiverNearPlayer(player: ServerPlayer, quest: JsonObject) {
        if (quest.get("giverCaptured")?.takeIf { it.isJsonPrimitive }?.asBoolean == true) return
        val giverUuidStr = quest.get("giverUuid")?.takeIf { it.isJsonPrimitive }?.asString ?: return
        val level = player.serverLevel()
        val giver = CobblebrainWorldSave.followers[giverUuidStr]?.first
            ?.takeIf { it.isAlive && !it.isRemoved && it.level() == level }
            ?: runCatching { level.getEntity(UUID.fromString(giverUuidStr)) as? PokemonEntity }.getOrNull()
                ?.takeIf { it.isAlive && !it.isRemoved && it.pokemon.getOwnerUUID() == null }
            ?: return
        val maxDist = (PlayerNicknameManager.getInteractionRadius(player.uuid) - 1.5).coerceAtLeast(1.5).toFloat()
        if (giver.distanceTo(player) > maxDist) {
            giver.teleportTo(player.x, player.y, player.z)
            giver.navigation.stop()
        }
    }

    fun onBattleVictory(event: BattleVictoryEvent) {
        val battle = event.battle
        for (player in battle.players) {
            val myActor = battle.actors.firstOrNull { it.uuid == player.uuid } ?: continue
            if (!event.winners.contains(myActor)) {
                resetBattleQuestStarted(player)
            }
        }

        for (player in battle.players) {
            val myActor = battle.actors.firstOrNull { it.uuid == player.uuid } ?: continue

            // Record battle result event for all active Pokémon
            val opponents = battle.actors.filter { it != myActor }
            val opponentName = opponents.joinToString(", ") { it.getName().string }
            val isWild = opponents.all { false }
            val won = event.winners.contains(myActor)
            val battleResult = if (won) "won" else "lost"
            val ativos0 = PokemonQuery.findActivePokemon(player)
            ativos0.forEach { p ->
                RecentEventsSystem.recordEvent(
                    p.uuid,
                    RecentEventsSystem.BattleEvent(
                        opponent = opponentName,
                        result = battleResult,
                        isWild = isWild,
                        timestamp = System.currentTimeMillis()
                    )
                )
            }

            if (PlayerNicknameManager.isDialogueOnBattleEnabled(player.uuid)) {
                lastBattleDialogueTime[player.uuid] = System.currentTimeMillis()
                scheduledMessages[player.uuid]?.clear()
            }

            if (won) {
                var sent = false

                for (loser in event.losers) {
                    val defeatedName = loser.getName().string
                    adjustKarma(player, defeatedName, -1)

                    val ativos = PokemonQuery.findActivePokemon(player)
                    val activeQuest = CobblebrainWorldSave.getActiveQuest(player)

                    if (activeQuest != null && activeQuest.get("type").asString == "BATTLE") {
                        val targetSpecies = activeQuest.get("targetSpecies").asString

                        if (defeatedName.equals(targetSpecies, ignoreCase = true)) {
                            val giverName =
                                CobblebrainWorldSave.getGiverNameFromQuest(activeQuest)

                            bringQuestGiverNearPlayer(player, activeQuest)

                            val storyId = activeQuest.get("storyId")?.asString ?: "generic"

                            if (storyId != "generic") {
                                activeQuest.addProperty("battleDefeated", true)
                                CobblebrainWorldSave.save()
                                player.sendSystemMessage(
                                    Component.translatable("cobblebrain.quest.story_event", targetSpecies, giverName)
                                        .withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD)
                                )
                            } else {
                                player.sendSystemMessage(
                                    Component.translatable("cobblebrain.quest.battle_success", targetSpecies, giverName)
                                        .withStyle(ChatFormatting.GREEN, ChatFormatting.BOLD)
                                )
                                CobblebrainWorldSave.moveQuest(
                                    player.uuid.toString(),
                                    activeQuest.get("giverUuid").asString,
                                    "BATTLE",
                                    "COMPLETED"
                                )
                            }
                            syncQuests?.invoke(player)
                            

                            if (!OfflinePlayers.isOffline(player.uuid)) {
                                val prompt = buildPrompt(
                                    player,
                                    ativos,
                                    "IMPORTANT: ${player.name.string} defeated the $targetSpecies and completed $giverName's battle quest! $giverName should thank the player and react to the victory!"
                                )

                                isWaitingForQuestResponse[player.uuid] = true
                                questResponseTimeout[player.uuid] = player.server.tickCount.toLong() + 600 // 30s
                                sendToPlayer?.invoke(player, prompt)
                            }

                            adjustKarma(player, giverName, 2)
                            giveReward(player, giverName)
                            val targetLevel = loser.pokemonList.firstOrNull()?.originalPokemon?.level ?: 0
                            giveQuestXp(player, activeQuest, targetLevel)

                            sent = true
                        }
                    }
                }

                // Victory without quest
                if (!sent && PlayerNicknameManager.isDialogueOnBattleEnabled(player.uuid)) {
                    if (!OfflinePlayers.isOffline(player.uuid)) {
                        val ativos = PokemonQuery.findActivePokemon(player)

                        val prompt = buildPrompt(
                            player,
                            ativos,
                            "IMPORTANT: ${player.name.string}'s team has just won a battle. The Pokémon react to the victory."
                        )

                        sendToPlayer?.invoke(player, prompt)
                    }
                }

            } else {
                // Defeat
                // Sync cooldowns for player
                vito.cobblebrain.sensors.PokemonCommands.syncCooldowns(player)
                if (PlayerNicknameManager.isDialogueOnBattleEnabled(player.uuid) && !OfflinePlayers.isOffline(player.uuid)) {
                    val ativos = PokemonQuery.findActivePokemon(player)

                    val prompt = buildPrompt(
                        player,
                        ativos,
                        "IMPORTANT: ${player.name.string}'s team has lost the battle. Pokémon are exhausted or concerned."
                    )

                    sendToPlayer?.invoke(player, prompt)
                }
            }
        }
    }

    fun onPokemonDeath(entity: PokemonEntity, source: DamageSource) {
        val speciesName = entity.pokemon.species.name
        val directAttacker = source.entity
        val server = (entity.level() as? ServerLevel)?.server ?: currentServer

        // Clean up follower / secondary bubble / wild attention state for dead wild Pokémon
        if (entity.pokemon.getOwnerUUID() == null) {
            val followerIter = CobblebrainWorldSave.followers.entries.iterator()
            while (followerIter.hasNext()) {
                val entry = followerIter.next()
                val followerEntity = entry.value.first
                val goal = entry.value.third
                if (followerEntity.uuid == entity.uuid || followerEntity.pokemon.uuid == entity.pokemon.uuid) {
                    MobBridge.removeGoal?.invoke(followerEntity, goal)
                    followerEntity.navigation.stop()
                    followerIter.remove()
                    discardSecondaryBubble(followerEntity.uuid)
                    clearWildAttention(followerEntity.uuid)
                }
            }
            discardSecondaryBubble(entity.uuid)
            discardSecondaryBubble(entity.pokemon.uuid)
            clearWildAttention(entity.uuid)
            clearWildAttention(entity.pokemon.uuid)
            guaranteedCatchByPokemonUuid.remove(entity.pokemon.uuid)

            val candidateGiverIds = setOf(entity.uuid.toString(), entity.pokemon.uuid.toString())
            val questsRoot = CobblebrainWorldSave.data.getAsJsonObject("quests")
            val activeMatches = if (questsRoot != null) {
                val list = mutableListOf<JsonObject>()
                val storyObj = questsRoot.get("active_story")?.takeIf { it.isJsonObject }?.asJsonObject
                if (storyObj != null && storyObj.size() > 0) list.add(storyObj)
                questsRoot.get("active_secondary")?.takeIf { it.isJsonArray }?.asJsonArray?.forEach { el ->
                    if (el.isJsonObject) list.add(el.asJsonObject)
                }
                list.filter { q ->
                    q.get("status")?.takeIf { it.isJsonPrimitive }?.asString == "IN_PROGRESS" &&
                        q.get("giverCaptured")?.takeIf { it.isJsonPrimitive }?.asBoolean != true &&
                        (
                            q.get("giverPokemonUuid")?.takeIf { it.isJsonPrimitive }?.asString in candidateGiverIds ||
                                q.get("giverUuid")?.takeIf { it.isJsonPrimitive }?.asString in candidateGiverIds
                        )
                }
            } else emptyList()

            if (activeMatches.isNotEmpty()) {
                // Determine if death was caused by a player (direct attack, TNT/projectile, player's Pokémon, or knockback/killCredit)
                val responsiblePlayer: ServerPlayer?
                val causeDescription: (String) -> String

                when {
                    directAttacker is ServerPlayer -> {
                        responsiblePlayer = directAttacker
                        val pName = directAttacker.name.string
                        causeDescription = { giverName ->
                            when (source.msgId) {
                                "explosion.player", "explosion" ->
                                    "$pName killed $giverName with an explosion (TNT/explosive)"
                                "arrow", "trident", "thrown", "fireball" ->
                                    "$pName killed $giverName with a ranged attack (${source.msgId})"
                                "magic", "indirectMagic" ->
                                    "$pName killed $giverName with magic/potion"
                                else ->
                                    "$pName directly attacked and killed $giverName"
                            }
                        }
                    }
                    directAttacker is PokemonEntity && directAttacker.pokemon.getOwnerUUID() != null -> {
                        val ownerId = directAttacker.pokemon.getOwnerUUID()!!
                        responsiblePlayer = server?.playerList?.getPlayer(ownerId)
                        val attackerPokeName = directAttacker.pokemon.nickname?.string?.takeIf { it.isNotBlank() }
                            ?: directAttacker.pokemon.species.name
                        val pName = responsiblePlayer?.name?.string ?: "their trainer"
                        causeDescription = { giverName ->
                            "$attackerPokeName (belonging to $pName) attacked and killed $giverName. NOTE: $attackerPokeName itself dealt the fatal blow — do NOT make $attackerPokeName blame $pName as if $pName attacked $giverName directly"
                        }
                    }
                    entity.killCredit is ServerPlayer -> {
                        val creditPlayer = entity.killCredit as ServerPlayer
                        responsiblePlayer = creditPlayer
                        val pName = creditPlayer.name.string
                        causeDescription = { giverName ->
                            "$giverName died from ${source.msgId} right after being hurt or pushed by $pName"
                        }
                    }
                    else -> {
                        responsiblePlayer = null
                        causeDescription = { giverName ->
                            "$giverName died from ${source.msgId}"
                        }
                    }
                }

                if (responsiblePlayer != null) {
                    println("[DEBUG] ${responsiblePlayer.name.string} causou a morte do quest giver $speciesName (${source.msgId})")
                    adjustKarma(responsiblePlayer, speciesName, -3)
                    adjustKillCount(responsiblePlayer, speciesName, 1)
                }

                for (quest in activeMatches) {
                    val ownerUuidStr = quest.get("ownerUuid")?.takeIf { it.isJsonPrimitive }?.asString ?: continue
                    val ownerUuid = runCatching { UUID.fromString(ownerUuidStr) }.getOrNull() ?: continue
                    val oldGiverUuid = quest.get("giverUuid")?.takeIf { it.isJsonPrimitive }?.asString ?: continue
                    val questType = quest.get("type")?.takeIf { it.isJsonPrimitive }?.asString ?: continue
                    val giverName = entity.pokemon.nickname?.string?.takeIf { it.isNotBlank() }
                        ?: CobblebrainWorldSave.getGiverNameFromQuest(quest)

                    CobblebrainWorldSave.moveQuest(ownerUuidStr, oldGiverUuid, questType, "ABANDONED")

                    val ownerPlayer = server?.playerList?.getPlayer(ownerUuid)
                    ownerPlayer?.let { p ->
                        syncQuests?.invoke(p)
                        if (responsiblePlayer != null) {
                            p.sendSystemMessage(
                                Component.translatable("cobblebrain.quest.abandoned.giver_killed", giverName)
                                    .withStyle(ChatFormatting.RED, ChatFormatting.BOLD)
                            )
                            if (!OfflinePlayers.isOffline(p.uuid)) {
                                val ativos = PokemonQuery.findActivePokemon(p)
                                val reason = causeDescription(giverName)
                                val prompt = buildPrompt(
                                    p,
                                    ativos,
                                    "IMPORTANT: $reason! Because $giverName died before their $questType quest could be finished, the quest was cancelled. React naturally and accurately to who actually caused it."
                                )
                                isWaitingForQuestResponse[p.uuid] = true
                                questResponseTimeout[p.uuid] = p.server?.tickCount?.toLong()?.plus(600) ?: 0L
                                sendToPlayer?.invoke(p, prompt)
                            }
                        } else {
                            p.sendSystemMessage(
                                Component.translatable("cobblebrain.quest.abandoned.giver_died", giverName)
                                    .withStyle(ChatFormatting.YELLOW, ChatFormatting.BOLD)
                            )
                        }
                    }
                }
                return
            }
        }

        // Standard non-quest player kill karma/count
        val playerKiller = directAttacker as? ServerPlayer ?: return
        println("[DEBUG] ${playerKiller.name.string} matou $speciesName")
        adjustKarma(playerKiller, speciesName, -1)
        adjustKillCount(playerKiller, speciesName, 1)
    }

    //fun ensureChatRunning() {
    //if (chatThread == null || !chatThread!!.isAlive) {
    //println("[CobbleBrain] AI not running, starting...")

    //chatThread = Thread {
    //try {
    //val chave = KeyManager.rotator.current()

    // Informational warning only — no hard stop
    //if (chave.isBlank()) {
    // println("[CobbleBrain] No API key configured. Assuming local / unauthenticated LLM.")
    //}

    //val chat = AIHandler("cobblebrain")
    //chat.start()

    //} catch (e: Exception) {
    //e.printStackTrace()
    //}
    //}

    //chatThread!!.start()
    //}
    //}

    fun onPlayerChat(player: ServerPlayer, text: String, isStt: Boolean = false): Boolean {
        if (OfflinePlayers.isOffline(player.uuid)) {
            if (OfflinePlayers.isOfflineTalk(player.uuid)) {
                OfflineDialogueManager.handleOfflineTalk(player)
            }
            return true
        }

        if (isWaitingForQuestResponse[player.uuid] == true) {
            if (pendingInterruption[player.uuid] != true) {
                player.sendSystemMessage(
                    Component.translatable("cobblebrain.quest.interrupt_warning")
                        .withStyle(ChatFormatting.YELLOW, ChatFormatting.ITALIC)
                )
                pendingInterruption[player.uuid] = true
                return false
            }
        }

        // Reset states if message goes through
        isWaitingForQuestResponse[player.uuid] = false
        pendingInterruption[player.uuid] = false

        scheduledMessages[player.uuid]?.clear()
        justSentMessage[player.uuid] = true
        player.server?.tickCount?.let { tickCount ->
            activeWildAttentions.values.filter { it.playerUuid == player.uuid }.forEach {
                it.expireTick = tickCount.toLong() + 600L
            }
        }
        val ativos = PokemonQuery.findActivePokemon(player)

        if (ativos.isNotEmpty()) {
            ativos.forEach { p ->
                vito.cobblebrain.engine.StoryListenerManager.onPokemonTalk(player, p.species.name)
            }
        } else {
            vito.cobblebrain.engine.StoryListenerManager.onPokemonTalk(player, "")
        }

        val formattedText = if (isStt) {
            "[Voice Input / Speech-to-Text Notice: This player message was transcribed using microphone speech recognition. It may contain transcription or phonetic inaccuracies, particularly regarding Pokémon names, moves, or game terms. Interpret player intent accordingly.]\n\n${player.name.string} said: $text"
        } else if (text.startsWith("${player.name.string} said:")) {
            text
        } else {
            "${player.name.string} said: $text"
        }

        val worldCtx = collectWorldContext(player)
        val hasListeningActive = ativos.any { p ->
            val name = p.nickname?.string?.takeIf { it.isNotBlank() } ?: p.species.name
            !PokemonQuery.isPokemonSleeping(p) &&
                MemorySystem.loadPersonality(p.uuid.toString(), name).effectiveCanTalk
        }
        val hasListeningNearby = (worldCtx.nearbyPokemonEntities + worldCtx.nearbyPastureEntities).any { entity ->
            val p = entity.pokemon
            val name = p.nickname?.string?.takeIf { it.isNotBlank() } ?: p.species.name
            entity.isAlive &&
                !entity.isRemoved &&
                p.currentHealth > 0 &&
                !entity.isSleeping &&
                !PokemonQuery.isPokemonSleeping(p) &&
                MemorySystem.loadPersonality(p.uuid.toString(), name).effectiveCanTalk
        }
        val hasListeningSharedOther = isSharedMultiplayerDialogueActive(player) &&
            selectSharedOtherTrainerPokemon(player, worldCtx.nearbyOtherPlayerPokemonEntities, text).isNotEmpty()
        if (!hasListeningActive && !hasListeningNearby && !hasListeningSharedOther) {
            player.sendSystemMessage(
                Component.literal("* ")
                    .append(Component.translatable("cobblebrain.dialogue.no_pokemon_heard"))
                    .append(" *")
                    .withStyle(ChatFormatting.GRAY, ChatFormatting.ITALIC)
            )
            return true
        }

        // Automatic wild quest roll when player speaks (strictly truly wild Pokémon, never pastured/other-player owned)
        var questPromptDirective: String? = null
        if (config.outputQuests) {
            val activeQuests = CobblebrainWorldSave.getActiveQuests(player)
            val hasActiveQuest = activeQuests.any { it.get("status")?.asString == "IN_PROGRESS" }
            if (!hasActiveQuest) {
                val trulyWildNearby = worldCtx.nearbyPokemonEntities.filter {
                    isTrulyWildPokemonEntity(it) && !CobblebrainWorldSave.isWildGiverBusy(it)
                }
                if (trulyWildNearby.isNotEmpty() && Random.nextDouble() <= config.wildQuestChance) {
                    val giverEntity = trulyWildNearby.random()
                    val giverName = giverEntity.pokemon.nickname?.string ?: giverEntity.pokemon.species.name
                    val roll = Random.nextInt(4) // 0 = Advice, 1 = Item, 2 = Battle, 3 = Treasure
                    when (roll) {
                        0 -> {
                            CobblebrainWorldSave.createAdviceQuest(player, giverEntity)
                            val q = CobblebrainWorldSave.getActiveQuests(player).lastOrNull()
                            val issue = q?.get("issue")?.asString ?: "personal problem"
                            player.sendSystemMessage(
                                Component.translatable("cobblebrain.quest.started.advice", giverName, issue)
                                    .withStyle(ChatFormatting.YELLOW)
                            )
                            questPromptDirective = "\n\n[QUEST EVENT]\n$giverName has just started an ADVICE quest about '$issue'. It wants advice or guidance from ${player.name.string}. Express this concern and ask for advice naturally in dialogue."
                        }
                        1 -> {
                            CobblebrainWorldSave.createItemQuest(player, giverEntity)
                            val q = CobblebrainWorldSave.getActiveQuests(player).lastOrNull()
                            val targetItem = q?.get("target")?.asString ?: "items"
                            val amount = q?.get("amount")?.asInt ?: 3
                            player.sendSystemMessage(
                                Component.translatable("cobblebrain.quest.started.item", giverName)
                                    .withStyle(ChatFormatting.YELLOW)
                            )
                            questPromptDirective = "\n\n[QUEST EVENT]\n$giverName has just started an ITEM quest and would like ${player.name.string} to help gather x$amount $targetItem. Mention this request naturally in dialogue."
                        }
                        2 -> {
                            CobblebrainWorldSave.createBattleQuest(player, giverEntity)
                            val q = CobblebrainWorldSave.getActiveQuests(player).lastOrNull()
                            val targetSpecies = q?.get("targetSpecies")?.asString ?: "foe"
                            player.sendSystemMessage(
                                Component.translatable("cobblebrain.quest.started.battle", giverName)
                                    .withStyle(ChatFormatting.YELLOW)
                            )
                            questPromptDirective = "\n\n[QUEST EVENT]\n$giverName has just started a BATTLE quest and wants ${player.name.string} to defeat a wild $targetSpecies in a Pokémon battle. Explain why and ask the player naturally in dialogue."
                        }
                        3 -> {
                            CobblebrainWorldSave.createTreasureQuest(player, giverEntity)
                            val q = CobblebrainWorldSave.getActiveQuests(player).lastOrNull()
                            val tx = q?.get("targetX")?.asInt ?: player.blockX
                            val tz = q?.get("targetZ")?.asInt ?: player.blockZ
                            player.sendSystemMessage(
                                Component.translatable("cobblebrain.quest.started.treasure", giverName)
                                    .withStyle(ChatFormatting.YELLOW)
                            )
                            questPromptDirective = "\n\n[QUEST EVENT]\n$giverName has just started a TREASURE quest: a lost item storage is hidden near ($tx, $tz). Ask ${player.name.string} for help finding it naturally in dialogue."
                        }
                    }
                }
            }
        }

        val fullText = formattedText + (questPromptDirective ?: "")
        if (config.enableAiMemoryRetrieval) {
            lastPromptContext[player.uuid] = Pair(ativos, "\n\n$fullText")
        }
        val prompt = buildPrompt(player, ativos, "\n\n$fullText")

        // Send prompt to client for processing
        sendToPlayer?.invoke(player, prompt)
        return true
    }

    /**
     * Rebuilds and sends a prompt for a player using the last known context plus a forced memory.
     * Called by the server after the client intercepts BEGIN_MEMORY_SEARCH and selects a memory.
     */
    fun rebuildPromptForPlayer(player: ServerPlayer, forcedMemory: String) {
        val (pokemons, moreText) = lastPromptContext.remove(player.uuid) ?: return
        val prompt = buildPrompt(player, pokemons, moreText, forcedRelevantMemory = forcedMemory.ifBlank { null })
        sendToPlayer?.invoke(player, prompt)
    }


    fun cleanSpeakerDisplayName(rawSpeakerName: String): String {
        val clean = rawSpeakerName.replace(Regex("\\s*\\(.*?\\)"), "").trim()
        return if (clean.contains("_")) {
            val parts = clean.split("_")
            val suffix = parts.lastOrNull()
            if (suffix != null && suffix.length == 4) {
                clean.substringBeforeLast("_")
            } else {
                clean
            }
        } else {
            clean
        }
    }

    fun extractSpeakerEntity(
        rawSpeakerName: String,
        nearbyWildEntities: List<PokemonEntity>
    ): PokemonEntity? {
        val clean = rawSpeakerName.replace(Regex("\\s*\\(.*?\\)"), "").trim()
        val (speciesPrefix, uuid4) = if (clean.contains("_")) {
            val parts = clean.split("_")
            val possibleUuid = parts.lastOrNull()?.takeIf { it.length == 4 }
            val prefix = if (possibleUuid != null) clean.substringBeforeLast("_") else clean
            Pair(prefix, possibleUuid)
        } else {
            Pair(clean, null)
        }

        return if (uuid4 != null) {
            nearbyWildEntities.firstOrNull { entity ->
                entity.uuid.toString().substring(0, 4).equals(uuid4, ignoreCase = true) ||
                entity.pokemon.uuid.toString().substring(0, 4).equals(uuid4, ignoreCase = true)
            } ?: nearbyWildEntities.firstOrNull { entity ->
                val poke = entity.pokemon
                poke.species.name.equals(speciesPrefix, ignoreCase = true) ||
                poke.species.resourceIdentifier.path.equals(speciesPrefix, ignoreCase = true) ||
                poke.nickname?.string?.equals(speciesPrefix, ignoreCase = true) == true ||
                entity.displayName?.string?.equals(speciesPrefix, ignoreCase = true) == true ||
                entity.name.string.equals(speciesPrefix, ignoreCase = true)
            }
        } else {
            nearbyWildEntities.firstOrNull { entity ->
                val poke = entity.pokemon
                poke.species.name.equals(speciesPrefix, ignoreCase = true) ||
                poke.species.resourceIdentifier.path.equals(speciesPrefix, ignoreCase = true) ||
                poke.nickname?.string?.equals(speciesPrefix, ignoreCase = true) == true ||
                entity.displayName?.string?.equals(speciesPrefix, ignoreCase = true) == true ||
                entity.name.string.equals(speciesPrefix, ignoreCase = true)
            }
        }
    }

    fun extractSpeakerPokemon(
        player: ServerPlayer,
        rawSpeakerName: String,
        activePokemons: List<Pokemon> = PokemonQuery.findActivePokemon(player),
        nearbyWildEntities: List<PokemonEntity> = collectWorldContext(player).nearbyPokemonEntities,
        nearbyPastureEntities: List<PokemonEntity> = emptyList()
    ): Pokemon? {
        val clean = rawSpeakerName.replace(Regex("\\s*\\(.*?\\)"), "").trim()
        val (speciesPrefix, _) = if (clean.contains("_")) {
            val parts = clean.split("_")
            val possibleUuid = parts.lastOrNull()?.takeIf { it.length == 4 }
            val prefix = if (possibleUuid != null) clean.substringBeforeLast("_") else clean
            Pair(prefix, possibleUuid)
        } else {
            Pair(clean, null)
        }

        val aliases = pokemonAliasMap[player.uuid] ?: emptyMap()
        val targetUuid = aliases[clean]
            ?: aliases.entries.firstOrNull { it.key.equals(clean, ignoreCase = true) }?.value
            ?: aliases[speciesPrefix]
            ?: aliases.entries.firstOrNull { it.key.equals(speciesPrefix, ignoreCase = true) }?.value

        // 1. Try active party Pokémon
        val activeSpeaker = activePokemons.firstOrNull { p ->
            (targetUuid != null && p.uuid == targetUuid) ||
            (targetUuid == null && (
                p.species.name.equals(clean, ignoreCase = true) ||
                p.species.resourceIdentifier.path.equals(clean, ignoreCase = true) ||
                p.nickname?.string?.equals(clean, ignoreCase = true) == true ||
                p.species.name.equals(speciesPrefix, ignoreCase = true) ||
                p.species.resourceIdentifier.path.equals(speciesPrefix, ignoreCase = true)
            ))
        }
        if (activeSpeaker != null) return activeSpeaker

        // 2. Try nearby owned pasture Pokémon entities
        if (nearbyPastureEntities.isNotEmpty()) {
            val matchedPasture = if (targetUuid != null) {
                nearbyPastureEntities.firstOrNull { it.pokemon.uuid == targetUuid || it.uuid == targetUuid }
            } else {
                extractSpeakerEntity(clean, nearbyPastureEntities)
            }
            if (matchedPasture != null) return matchedPasture.pokemon
        }

        // 3. Try nearby wild Pokémon entities
        val matchedWild = if (targetUuid != null) {
            nearbyWildEntities.firstOrNull { it.uuid == targetUuid || it.pokemon.uuid == targetUuid }
        } else {
            extractSpeakerEntity(clean, nearbyWildEntities)
        }

        return matchedWild?.pokemon
    }

    // DO NOT alter tick/loop behavior of flush
    private fun flushScheduledMessages(server: MinecraftServer) {
        val currentTick = server.tickCount.toLong()

        // Iterate through all online players
        for (player in server.playerList.players) {
            val playerMessages = scheduledMessages[player.uuid] ?: continue
            val ready = playerMessages.filter { it.sendAtTick <= currentTick }

            if (ready.isNotEmpty()) {
                ready.forEach { msg ->
                    if (msg.text.startsWith("#") ||
                        (!config.showFriendship && (msg.text.startsWith("friendship", ignoreCase = true) || (msg.text.startsWith("%") && msg.text.contains(":"))))
                    ) {
                        return@forEach
                    }

                    val text = DialogueFilter.cleanSpeechText(msg.text)
                    if (text.isBlank()) return@forEach

                    val rawName = text.substringBefore(":").trim()
                    val isSystemMsg = (config.showFriendship && (text.startsWith("%") || text.startsWith("Friendship", ignoreCase = true)) && text.contains(":")) ||
                                      DialogueFilter.isErrorResponse(text)

                    if (DialogueFilter.isReservedSystemKeyword(rawName) && !isSystemMsg) return@forEach

                    // Try to resolve speaker by nickname OR species
                    val ativos = PokemonQuery.findActivePokemon(msg.player)
                    val worldCtx = collectWorldContext(msg.player)
                    val wildEntities = worldCtx.nearbyPokemonEntities
                    val pastureEntities = worldCtx.nearbyPastureEntities
                    val wilds = wildEntities.map { it.pokemon }
                    val pastures = pastureEntities.map { it.pokemon }
                    val participantes = ativos + pastures + wilds

                    val isPlayer = server.playerList.players.any { it.name.string.equals(rawName, ignoreCase = true) }

                    val speaker = msg.speaker ?: extractSpeakerPokemon(msg.player, rawName, ativos, wildEntities, pastureEntities) ?: run {
                        val aliases = pokemonAliasMap[msg.player.uuid] ?: emptyMap()

                        // EXACT MATCH
                        var uuid = aliases[rawName]

                        // CASE-INSENSITIVE MATCH
                        if (uuid == null) {
                            uuid = aliases.entries.firstOrNull {
                                it.key.equals(rawName, ignoreCase = true)
                            }?.value
                        }

                        // FALLBACK: try stripping #1/#2
                        if (uuid == null) {
                            val cleaned = rawName.substringBefore("#").trim()
                            uuid = aliases.entries.firstOrNull {
                                it.key.substringBefore("#").equals(cleaned, ignoreCase = true)
                            }?.value
                        }

                        var found = participantes.find { it.uuid == uuid }
                        if (found == null) {
                            val suffix = if (rawName.contains("_")) rawName.substringAfterLast("_") else null
                            if (suffix != null && suffix.length == 4) {
                                found = participantes.find { it.uuid.toString().startsWith(suffix, ignoreCase = true) }
                            }
                        }
                        if (found == null) {
                            found = participantes.find {
                                it.nickname?.string.equals(rawName, ignoreCase = true) ||
                                it.species.name.equals(rawName, ignoreCase = true) ||
                                it.species.resourceIdentifier.path.equals(rawName, ignoreCase = true)
                            }
                        }
                        found
                    }

                    // If not player, not friendship/system message, and no valid speaker (active or nearby wild) found, treat as ghost Pokémon
                    if (speaker == null && !isPlayer && !isSystemMsg) {
                        return@forEach
                    }

                    val cosmeticText = if (msg.preserveDisplayName) {
                        text
                    } else {
                        val cleanSpeakerName = cleanSpeakerDisplayName(rawName)
                        if (text.contains(":") && cleanSpeakerName != rawName) {
                            "$cleanSpeakerName: ${text.substringAfter(":")}"
                        } else {
                            text
                        }
                    }

                    if (config.dialogueInChat) {
                        val isError = DialogueFilter.isErrorResponse(cosmeticText)

                        val component = if (
                            config.showFriendship &&
                            (cosmeticText.startsWith("%") || cosmeticText.startsWith("Friendship", ignoreCase = true)) &&
                            cosmeticText.contains(":")
                        ) {
                            val name = if (cosmeticText.startsWith("%")) {
                                cosmeticText.substring(1).substringBefore(":").trim()
                            } else {
                                cosmeticText.substringAfter("Friendship", "").substringBefore(":").trim()
                            }
                            val change = cosmeticText.substringAfter(":").trim()
                            val isPos = !change.startsWith("-")
                            Component.literal("Friendship $name: $change").withStyle(if (isPos) ChatFormatting.GREEN else ChatFormatting.RED)
                        } else if (isError) {
                            Component.literal(cosmeticText).withStyle { style ->
                                style.withColor(ChatFormatting.RED)
                            }
                        } else {
                            // Normal message
                            Component.literal(cosmeticText)
                        }

                        player.sendSystemMessage(component)
                        if (!isSystemMsg && !isError && msg.sharedRecipients.isNotEmpty()) {
                            msg.sharedRecipients.forEach { recipientUuid ->
                                val recipient = server.playerList.getPlayer(recipientUuid)
                                if (recipient != null && recipient != player && recipient.isAlive && !recipient.isRemoved) {
                                    recipient.sendSystemMessage(component)
                                }
                            }
                        }
                    }

                    speaker?.let { pokemon ->
                        val entity = pokemon.entity
                            ?: pastureEntities.firstOrNull { it.pokemon == pokemon || it.pokemon.uuid == pokemon.uuid }
                            ?: wildEntities.firstOrNull { it.pokemon == pokemon || it.pokemon.uuid == pokemon.uuid }
                            ?: worldCtx.nearbyOtherPlayerPokemonEntities.firstOrNull { it.pokemon == pokemon || it.pokemon.uuid == pokemon.uuid }
                        if (entity != null &&
                            (pokemon.getOwnerUUID() == null || pokemon.getOwnerUUID() == msg.player.uuid) &&
                            vito.cobblebrain.sensors.isPokemonEntitySleeping(entity)
                        ) {
                            vito.cobblebrain.sensors.stopRestAndSleep(pokemon, entity, server)
                        }
                        if (entity != null && isPasturedPokemonEntity(entity)) {
                            markPastureParticipant(msg.player.uuid, pokemon.uuid, currentTick)
                        }
                        val resolvedTargetEntity = resolveTargetEntity(
                            msg.player,
                            msg.targetName,
                            ativos,
                            wildEntities + worldCtx.nearbyOtherPlayerPokemonEntities,
                            pastureEntities
                        )
                        if (pokemon.getOwnerUUID() == null && entity != null) {
                            activateWildAttention(entity, msg.player, currentTick, resolvedTargetEntity)
                        }
                        val basePitch = entity?.uuid?.let { pokemonPitchMap[it] } ?: 1.0f
                        expressPokemon(pokemon, basePitch + msg.pitchMod)

                        if (entity != null && config.chatbubbles) {
                            val bubbleText = cosmeticText.substringAfter(":").trim()
                            spawnEntitySpeechBubble(server, entity, bubbleText, 100)
                        }

                        // Set social focus and spectators (per player)
                        if (resolvedTargetEntity != null && entity != null && entity.level() == resolvedTargetEntity.level()) {
                            entity.lookControl.setLookAt(resolvedTargetEntity, 30f, 30f)
                            entity.lookAt(resolvedTargetEntity, 30f, 30f)
                        }
                        val viewers = ativos.filter { other -> other != pokemon }
                        socialGazeByPlayer[msg.player.uuid] = SocialGazeState(
                            speaker = pokemon,
                            target = resolvedTargetEntity,
                            untilTick = server.tickCount.toLong() + 100, // ~5s
                            viewers = viewers
                        )

                        // Spectators: active Pokémon of the same player, excluding speaker
                        val speakerEntity = entity ?: pokemon.entity
                        viewers.forEach { other ->
                            val otherEntity = other.entity
                            if (otherEntity != null && speakerEntity != null && otherEntity.level() == speakerEntity.level()) {
                                otherEntity.lookControl.setLookAt(
                                    speakerEntity.x,
                                    speakerEntity.eyeY,
                                    speakerEntity.z,
                                    30f,
                                    30f
                                )
                            }
                        }
                    }
                }
                playerMessages.removeAll(ready)
            }
        }
    }


    // Map to control when to clear each bubble
    private val bubbleUntilTick = mutableMapOf<UUID, Long>()
    private val bubbleStands = mutableMapOf<UUID, UUID>()

    fun getBubbleY(entity: Entity): Double {
        val clearance = if (entity.bbHeight < 0.6f) 0.35 else 0.25
        val desiredY = entity.y + entity.bbHeight + clearance
        return desiredY - 2.10
    }

    fun spawnEntitySpeechBubble(
        server: MinecraftServer,
        entity: Entity,
        text: String,
        durationTicks: Int = 100,
        charsPerTick: Int = 1
    ) {
        if (entity is PokemonEntity && vito.cobblebrain.sensors.isPokemonEntitySleeping(entity)) {
            vito.cobblebrain.sensors.stopRestAndSleep(entity.pokemon, entity, server)
        }
        val level = entity.level()

        // Safely discard any existing speech bubble on this entity to prevent overlaps
        val oldStandUuid = bubbleStands.remove(entity.uuid)
        if (oldStandUuid != null) {
            val oldLevel = bubbleLevelMap.remove(oldStandUuid)
            val oldStand = oldLevel?.getEntity(oldStandUuid)
            if (oldStand is ArmorStand) {
                oldStand.discard()
            }
            bubbleUntilTick.remove(oldStandUuid)
            bubbleText.remove(oldStandUuid)
            bubbleProgress.remove(oldStandUuid)
            bubbleSpeed.remove(oldStandUuid)
        }

        val stand = ArmorStand(EntityType.ARMOR_STAND, level)
        stand.isInvisible = true
        stand.isNoGravity = true
        stand.isCustomNameVisible = true
        stand.addTag("Marker")
        stand.addTag("cobblebrain_chat_bubble")
        stand.moveTo(entity.x, getBubbleY(entity), entity.z)

        stand.customName = Component.literal("")

        level.addFreshEntity(stand)

        bubbleUntilTick[stand.uuid] = server.tickCount.toLong() + durationTicks
        bubbleStands[entity.uuid] = stand.uuid
        (level as? ServerLevel)?.let { bubbleLevelMap[stand.uuid] = it }

        bubbleText[stand.uuid] = text
        bubbleProgress[stand.uuid] = 0
        bubbleSpeed[stand.uuid] = charsPerTick
    }

    fun spawnSpeechBubble(
        server: MinecraftServer,
        pokemon: Pokemon,
        text: String,
        durationTicks: Int = 60,
        charsPerTick: Int = 1
    ) {
        val entity = pokemon.entity ?: return
        spawnEntitySpeechBubble(server, entity, text, durationTicks, charsPerTick)
    }


    fun tickBubbles(server: MinecraftServer) {
        if (bubbleUntilTick.isEmpty() && bubbleStands.isEmpty()) return
        val current = server.tickCount.toLong()

        // 1. Remove stands expirados
        val expired = bubbleUntilTick.filterValues { it <= current }.keys
        expired.forEach { standUuid ->
            val level = bubbleLevelMap.remove(standUuid)
            val stand = level?.getEntity(standUuid)
            if (stand is ArmorStand) {
                stand.discard()
            }
            bubbleUntilTick.remove(standUuid)
            bubbleText.remove(standUuid)
            bubbleProgress.remove(standUuid)
            bubbleSpeed.remove(standUuid)
            bubbleStands.entries.removeIf { it.value == standUuid }
        }

        // 2. Update position and typewriter of active stands
        val toRemove = mutableListOf<UUID>()
        bubbleStands.forEach { (pokemonUuid, standUuid) ->
            val level = bubbleLevelMap[standUuid]
            val poke = level?.getEntity(pokemonUuid)
            val stand = level?.getEntity(standUuid)

            if (poke != null && stand is ArmorStand) {
                stand.moveTo(poke.x, getBubbleY(poke), poke.z)

                // typewriter
                val text = bubbleText[standUuid]
                if (text != null) {
                    val speed = bubbleSpeed[standUuid] ?: 1
                    val prog = bubbleProgress[standUuid] ?: 0
                    val newProgress = (prog + speed).coerceAtMost(text.length)
                    bubbleProgress[standUuid] = newProgress
                    stand.customName = Component.literal(text.take(newProgress))
                }
            } else {
                // If Pokémon no longer exists in dimension, remove stand
                if (stand is ArmorStand) {
                    stand.discard()
                }
                toRemove.add(pokemonUuid)
                bubbleUntilTick.remove(standUuid)
                bubbleLevelMap.remove(standUuid)
                bubbleText.remove(standUuid)
                bubbleProgress.remove(standUuid)
                bubbleSpeed.remove(standUuid)
            }
        }

        toRemove.forEach { bubbleStands.remove(it) }
    }

    fun clearChatBubbles(server: MinecraftServer, strongMode: Boolean = false): Int {
        var count = 0
        server.allLevels.forEach { level ->
            val filter = java.util.function.Predicate<ArmorStand> { entity ->
                val isTagged = entity.tags.contains("cobblebrain_chat_bubble") || entity.tags.contains("cobblebrain_secondary_bubble")
                val isLegacyBubble = strongMode && entity.isInvisible && entity.isNoGravity && entity.tags.contains("Marker")
                isTagged || isLegacyBubble
            }
            val box = net.minecraft.world.phys.AABB(-30000000.0, -64.0, -30000000.0, 30000000.0, 320.0, 30000000.0)
            val stands = level.getEntitiesOfClass(ArmorStand::class.java, box, filter)
            stands.forEach { stand ->
                stand.discard()
                count++
            }
        }
        bubbleUntilTick.clear()
        bubbleStands.clear()
        bubbleText.clear()
        bubbleProgress.clear()
        bubbleSpeed.clear()
        bubbleLevelMap.clear()
        secondaryBubbleStands.clear()
        secondaryBubbleLevelMap.clear()
        secondaryBubbleState.clear()
        return count
    }

    private val secondaryBubbleStands = mutableMapOf<UUID, UUID>()          // pokemonEntityUuid -> standUuid
    private val secondaryBubbleLevelMap = mutableMapOf<UUID, ServerLevel>() // standUuid -> ServerLevel dimension
    private val secondaryBubbleState = mutableMapOf<UUID, String>()          // pokemonEntityUuid -> stateKey (for change detection)
    val guaranteedCatchPokemon: MutableSet<UUID> = ConcurrentHashMap.newKeySet()
    private val guaranteedCatchByPokemonUuid: MutableMap<UUID, MutableSet<UUID>> = ConcurrentHashMap()

    fun markGuaranteedCatchForCapture(pokemonUuid: UUID, playerUuid: UUID) {
        guaranteedCatchByPokemonUuid.computeIfAbsent(pokemonUuid) { ConcurrentHashMap.newKeySet() }.add(playerUuid)
    }

    fun getSecondaryBubblePos(entity: Entity): Vec3 {
        val yaw = (entity as? LivingEntity)?.yBodyRot ?: entity.yRot
        val yawRad = Math.toRadians(yaw.toDouble())
        val rightX = -Math.cos(yawRad)
        val rightZ = -Math.sin(yawRad)

        val halfWidth = entity.bbWidth * 0.5
        val shoulderDist = maxOf(0.40, halfWidth + 0.25)

        val desiredY = entity.y + maxOf(0.40, entity.bbHeight * 0.70)
        val targetY = desiredY - 2.10

        val targetX = entity.x + (rightX * shoulderDist)
        val targetZ = entity.z + (rightZ * shoulderDist)

        return Vec3(targetX, targetY, targetZ)
    }

    enum class SecondaryBubbleStatus(
        val id: String,
        val translationKey: String,
        val color: ChatFormatting
    ) {
        HOSTILE("hostile", "cobblebrain.status.hostile", ChatFormatting.RED),
        IRRITATED("irritated", "cobblebrain.status.irritated", ChatFormatting.YELLOW),
        CATCH_FOLLOWING("catch_following", "cobblebrain.status.catch_following", ChatFormatting.GREEN),
        CATCH("catch", "cobblebrain.status.guaranteed_catch", ChatFormatting.GREEN),
        FOLLOWING("following", "cobblebrain.status.following", ChatFormatting.AQUA);

        fun createComponent(): Component {
            return Component.translatable(translationKey).withStyle(color, ChatFormatting.BOLD)
        }
    }

    fun getSecondaryBubbleStatus(entity: PokemonEntity): SecondaryBubbleStatus? {
        if (entity.pokemon.getOwnerUUID() != null) return null

        val isHostile = CommandState.activeCommands[entity.uuid] == "hostile"
        if (isHostile) {
            return SecondaryBubbleStatus.HOSTILE
        }

        val isIrritated = CommandState.isWildIrritated(entity.uuid)
        if (isIrritated) {
            return SecondaryBubbleStatus.IRRITATED
        }

        val hasCatchTag = entity.tags.any { it.startsWith("cobblebrain:guaranteed_") }
        val isFollowing = CobblebrainWorldSave.followers.containsKey(entity.uuid.toString())

        return when {
            hasCatchTag && isFollowing -> SecondaryBubbleStatus.CATCH_FOLLOWING
            hasCatchTag -> SecondaryBubbleStatus.CATCH
            isFollowing -> SecondaryBubbleStatus.FOLLOWING
            else -> null
        }
    }

    fun discardSecondaryBubble(pokemonUuid: UUID?) {
        if (pokemonUuid == null) return
        val standUuid = secondaryBubbleStands.remove(pokemonUuid)
        if (standUuid != null) {
            val level = secondaryBubbleLevelMap.remove(standUuid)
            val stand = level?.getEntity(standUuid)
            if (stand is ArmorStand) {
                stand.discard()
            }
        }
        secondaryBubbleState.remove(pokemonUuid)
        guaranteedCatchPokemon.remove(pokemonUuid)
    }

    fun onPokemonCaptured(pokemon: Pokemon, captor: ServerPlayer? = null) {
        val pokemonUuid = pokemon.uuid
        val entityUuid = pokemon.entity?.uuid
        var matchedFollowerEntityUuid: UUID? = null

        val followerIter = CobblebrainWorldSave.followers.entries.iterator()
        while (followerIter.hasNext()) {
            val entry = followerIter.next()
            val followerEntity = entry.value.first
            val goal = entry.value.third
            if (followerEntity.pokemon.uuid == pokemonUuid || (entityUuid != null && followerEntity.uuid == entityUuid)) {
                matchedFollowerEntityUuid = followerEntity.uuid
                MobBridge.removeGoal?.invoke(followerEntity, goal)
                followerEntity.navigation.stop()
                followerIter.remove()
                discardSecondaryBubble(followerEntity.uuid)
                clearWildAttention(followerEntity.uuid)
            }
        }

        discardSecondaryBubble(pokemonUuid)
        entityUuid?.let {
            discardSecondaryBubble(it)
            clearWildAttention(it)
        }
        clearWildAttention(pokemonUuid)

        val candidateGiverIds = buildSet {
            add(pokemonUuid.toString())
            if (entityUuid != null) add(entityUuid.toString())
            if (matchedFollowerEntityUuid != null) add(matchedFollowerEntityUuid.toString())
        }

        val questsRoot = CobblebrainWorldSave.data.getAsJsonObject("quests")
        if (questsRoot != null) {
            val matchingQuests = mutableListOf<JsonObject>()
            val storyObj = questsRoot.get("active_story")?.takeIf { it.isJsonObject }?.asJsonObject
            if (storyObj != null && storyObj.size() > 0) {
                matchingQuests.add(storyObj)
            }
            questsRoot.get("active_secondary")?.takeIf { it.isJsonArray }?.asJsonArray?.forEach { el ->
                if (el.isJsonObject) matchingQuests.add(el.asJsonObject)
            }

            val server = captor?.server ?: currentServer
            val activeMatches = matchingQuests.filter { q ->
                q.get("status")?.takeIf { it.isJsonPrimitive }?.asString == "IN_PROGRESS" &&
                    (
                        q.get("giverPokemonUuid")?.takeIf { it.isJsonPrimitive }?.asString in candidateGiverIds ||
                            q.get("giverUuid")?.takeIf { it.isJsonPrimitive }?.asString in candidateGiverIds
                    )
            }

            for (quest in activeMatches) {
                val ownerUuidStr = quest.get("ownerUuid")?.takeIf { it.isJsonPrimitive }?.asString ?: continue
                val ownerUuid = runCatching { UUID.fromString(ownerUuidStr) }.getOrNull() ?: continue
                val oldGiverUuid = quest.get("giverUuid")?.takeIf { it.isJsonPrimitive }?.asString ?: continue
                val questType = quest.get("type")?.takeIf { it.isJsonPrimitive }?.asString ?: continue
                val ownerPlayer = server?.playerList?.getPlayer(ownerUuid) ?: captor?.takeIf { it.uuid == ownerUuid }
                val giverName = pokemon.nickname?.string?.takeIf { it.isNotBlank() }
                    ?: CobblebrainWorldSave.getGiverNameFromQuest(quest)

                val wasConvincedByOwner =
                    guaranteedCatchByPokemonUuid[pokemonUuid]?.contains(ownerUuid) == true ||
                        pokemon.entity?.tags?.contains("cobblebrain:guaranteed_$ownerUuid") == true
                val capturedByOwner = captor == null || captor.uuid == ownerUuid

                if (wasConvincedByOwner && capturedByOwner) {
                    if (questType == "ADVICE") {
                        CobblebrainWorldSave.moveQuest(ownerUuidStr, oldGiverUuid, "ADVICE", "COMPLETED")
                        ownerPlayer?.let { p ->
                            p.sendSystemMessage(
                                Component.translatable("cobblebrain.quest.advice_success", giverName)
                                    .withStyle(ChatFormatting.GREEN, ChatFormatting.BOLD)
                            )
                            adjustKarma(p, giverName, 5)
                            giveReward(p, giverName, isAdvice = true)
                            giveQuestXp(p, quest)
                            syncQuests?.invoke(p)
                            if (!OfflinePlayers.isOffline(p.uuid)) {
                                val ativos = PokemonQuery.findActivePokemon(p)
                                val prompt = buildPrompt(
                                    p,
                                    ativos,
                                    "IMPORTANT: ${p.name.string} convinced $giverName to join their team and captured it, completing its ADVICE quest! React naturally to this happy resolution."
                                )
                                isWaitingForQuestResponse[p.uuid] = true
                                questResponseTimeout[p.uuid] = p.server?.tickCount?.toLong()?.plus(600) ?: 0L
                                sendToPlayer?.invoke(p, prompt)
                            }
                        }
                    } else {
                        quest.addProperty("giverCaptured", true)
                        quest.addProperty("giverUuid", pokemonUuid.toString())
                        quest.addProperty("giverPokemonUuid", pokemonUuid.toString())
                        CobblebrainWorldSave.save()
                        ownerPlayer?.let { p ->
                            p.sendSystemMessage(
                                Component.translatable("cobblebrain.quest.giver_joined_keeps_quest", giverName)
                                    .withStyle(ChatFormatting.GREEN)
                            )
                            syncQuests?.invoke(p)
                        }
                    }
                } else {
                    CobblebrainWorldSave.moveQuest(ownerUuidStr, oldGiverUuid, questType, "ABANDONED")
                    ownerPlayer?.let { p ->
                        syncQuests?.invoke(p)
                        p.sendSystemMessage(
                            Component.translatable("cobblebrain.quest.abandoned.giver_captured", giverName)
                                .withStyle(ChatFormatting.YELLOW, ChatFormatting.BOLD)
                        )
                        if (!OfflinePlayers.isOffline(p.uuid)) {
                            val captorName = captor?.name?.string ?: p.name.string
                            val ativos = PokemonQuery.findActivePokemon(p)
                            val prompt = buildPrompt(
                                p,
                                ativos,
                                "IMPORTANT: $captorName just captured $giverName in a Poké Ball before finishing their $questType quest, so the quest was cancelled! React naturally to what just happened."
                            )
                            isWaitingForQuestResponse[p.uuid] = true
                            questResponseTimeout[p.uuid] = p.server?.tickCount?.toLong()?.plus(600) ?: 0L
                            sendToPlayer?.invoke(p, prompt)
                        }
                    }
                }
            }
        }

        guaranteedCatchByPokemonUuid.remove(pokemonUuid)
    }

    fun tickSecondaryBubbles(server: MinecraftServer) {
        val followerIter = CobblebrainWorldSave.followers.entries.iterator()
        while (followerIter.hasNext()) {
            val entry = followerIter.next()
            val followerEntity = entry.value.first
            val goal = entry.value.third
            if (followerEntity.isRemoved || !followerEntity.isAlive || followerEntity.pokemon.getOwnerUUID() != null) {
                MobBridge.removeGoal?.invoke(followerEntity, goal)
                followerIter.remove()
                discardSecondaryBubble(followerEntity.uuid)
            }
        }

        if (server.tickCount % 100 == 0) {
            for (player in server.playerList.players) {
                val level = player.serverLevel()
                val nearbyStands = level.getEntitiesOfClass(ArmorStand::class.java, player.boundingBox.inflate(48.0)) { stand ->
                    stand.tags.contains("cobblebrain_secondary_bubble") || stand.tags.contains("cobblebrain_chat_bubble")
                }
                for (stand in nearbyStands) {
                    val isSecondary = stand.tags.contains("cobblebrain_secondary_bubble")
                    val tracked = if (isSecondary) {
                        secondaryBubbleLevelMap.containsKey(stand.uuid)
                    } else {
                        bubbleLevelMap.containsKey(stand.uuid)
                    }
                    if (!tracked) {
                        stand.discard()
                    }
                }
            }
        }

        if (!config.chatbubbles) {
            if (secondaryBubbleStands.isNotEmpty()) {
                secondaryBubbleStands.keys.toList().forEach { discardSecondaryBubble(it) }
            }
            return
        }

        val toDiscard = mutableListOf<UUID>()
        secondaryBubbleStands.forEach { (pokemonUuid, standUuid) ->
            val level = secondaryBubbleLevelMap[standUuid]
            val poke = level?.getEntity(pokemonUuid) as? PokemonEntity
            val stand = level?.getEntity(standUuid) as? ArmorStand

            if (poke == null || !poke.isAlive || poke.isRemoved || poke.pokemon.getOwnerUUID() != null || stand == null || !stand.isAlive) {
                stand?.discard()
                toDiscard.add(pokemonUuid)
            } else {
                val status = getSecondaryBubbleStatus(poke)
                if (status == null) {
                    stand.discard()
                    toDiscard.add(pokemonUuid)
                } else {
                    val pos = getSecondaryBubblePos(poke)
                    stand.moveTo(pos.x, pos.y, pos.z)

                    if (secondaryBubbleState[pokemonUuid] != status.id) {
                        stand.customName = status.createComponent()
                        secondaryBubbleState[pokemonUuid] = status.id
                    }
                }
            }
        }
        toDiscard.forEach { discardSecondaryBubble(it) }

        val candidateUuids = mutableSetOf<UUID>()

        CobblebrainWorldSave.followers.values.forEach { triple ->
            candidateUuids.add(triple.first.uuid)
        }

        candidateUuids.addAll(CommandState.irritatedEntities.keys)

        CommandState.activeCommands.forEach { (uuid, action) ->
            if (action == "hostile") candidateUuids.add(uuid)
        }

        candidateUuids.addAll(guaranteedCatchPokemon)

        if (server.tickCount % 20 == 0) {
            for (player in server.playerList.players) {
                val level = player.serverLevel()
                val nearby = level.getEntitiesOfClass(PokemonEntity::class.java, player.boundingBox.inflate(32.0)) {
                    it.pokemon.getOwnerUUID() == null && it.tags.any { tag -> tag.startsWith("cobblebrain:guaranteed_") }
                }
                for (entity in nearby) {
                    guaranteedCatchPokemon.add(entity.uuid)
                    candidateUuids.add(entity.uuid)
                }
            }
        }

        for (candUuid in candidateUuids) {
            if (secondaryBubbleStands.containsKey(candUuid)) continue

            val entity = server.allLevels.firstNotNullOfOrNull { it.getEntity(candUuid) } as? PokemonEntity
            if (entity == null || !entity.isAlive || entity.isRemoved || entity.pokemon.getOwnerUUID() != null) {
                guaranteedCatchPokemon.remove(candUuid)
                continue
            }

            val status = getSecondaryBubbleStatus(entity) ?: continue
            val level = entity.level() as? ServerLevel ?: continue

            val stand = ArmorStand(EntityType.ARMOR_STAND, level)
            stand.isInvisible = true
            stand.isNoGravity = true
            stand.isCustomNameVisible = true
            stand.addTag("Marker")
            stand.addTag("cobblebrain_chat_bubble")
            stand.addTag("cobblebrain_secondary_bubble")

            val pos = getSecondaryBubblePos(entity)
            stand.moveTo(pos.x, pos.y, pos.z)
            stand.customName = status.createComponent()

            level.addFreshEntity(stand)

            secondaryBubbleStands[candUuid] = stand.uuid
            secondaryBubbleLevelMap[stand.uuid] = level
            secondaryBubbleState[candUuid] = status.id
        }
    }

    // ---------------         QUEST SECTION            -----------------------
    fun canBetray(player: ServerPlayer, giver: PokemonEntity): Boolean {
        val playerHealth = player.health
        val playerArmor = player.armorValue // total armor points

        val giverHealth = giver.health
        val physicalAttack = giver.pokemon.attack
        val specialAttack = giver.pokemon.specialAttack
        val giverDamage = maxOf(physicalAttack, specialAttack) / 10

        // Compare player health+armor with Pokémon health+damage
        return (playerHealth + playerArmor) <= (giverHealth + giverDamage * 1.2)
    }

    fun giveReward(player: ServerPlayer, giverName: String, isAdvice: Boolean = false) {
        val karmaRoot = CobblebrainWorldSave.data.getAsJsonObject("karma") ?: JsonObject().also { CobblebrainWorldSave.data.add("karma", it) }
        val playerKey = player.uuid.toString()

        val effectiveKarma = if (config.enableKarma) {
            var karma = if (karmaRoot.has(playerKey)) {
                karmaRoot.getAsJsonObject(playerKey).get(giverName)?.asInt ?: 0
            } else 0

            if (isAdvice) {
                karma -= 4
            }

            karma
        } else {
            0
        }

        val random = player.server.overworld().random
        val roll = random.nextFloat() * 100f

        val selectedTier = when {
            effectiveKarma >= 12 -> when {
                roll < 5 -> 3
                roll < 20 -> 2
                roll < 50 -> 1
                else -> 0
            }
            effectiveKarma >= 7 -> when {
                roll < 10 -> 2
                roll < 40 -> 1
                else -> 0
            }
            effectiveKarma >= 3 -> when {
                roll < 30 -> 1
                else -> 0
            }
            else -> 0
        }

        val rewardItem = when (selectedTier) {
            3 -> { // EPIC
                val subRoll = random.nextFloat() * 100f
                if (subRoll < 30) { // 30% of 5% = 1.5% total chance
                    ItemStack(CobblemonItems.MASTER_BALL, 1)
                } else {
                    listOf(
                        ItemStack(CobblemonItems.EXPERIENCE_CANDY_L, 1),
                        ItemStack(CobblemonItems.RARE_CANDY, Random.nextInt(1, 3)),
                        ItemStack(Items.GOLD_INGOT, Random.nextInt(3, 7))
                    ).random()
                }
            }
            2 -> listOf( // RARE
                ItemStack(CobblemonItems.ULTRA_BALL, Random.nextInt(2, 6)),
                ItemStack(CobblemonItems.EXPERIENCE_CANDY_M, Random.nextInt(1, 4)),
                ItemStack(CobblemonItems.RELIC_COIN_SACK, 1),
                ItemStack(Items.GOLDEN_APPLE, 1)
            ).random()
            1 -> listOf( // UNCOMMON
                ItemStack(CobblemonItems.GREAT_BALL, Random.nextInt(3, 7)),
                ItemStack(CobblemonItems.EXPERIENCE_CANDY_S, Random.nextInt(2, 6)),
                ItemStack(CobblemonItems.REVIVE, Random.nextInt(1, 3)),
                ItemStack(Items.IRON_INGOT, Random.nextInt(2, 5))
            ).random()
            else -> listOf( // COMMON
                ItemStack(Items.SWEET_BERRIES, Random.nextInt(8, 17)),
                ItemStack(CobblemonItems.POKE_BALL, Random.nextInt(4, 9)),
                ItemStack(Items.APPLE, Random.nextInt(3, 8)),
                ItemStack(Items.WHEAT, Random.nextInt(6, 13))
            ).random()
        }

        val count = rewardItem.count
        val itemNameComponent = rewardItem.hoverName.copy()
        val isMasterBall = rewardItem.item == CobblemonItems.MASTER_BALL

        // Epic sound for Master Ball
        if (isMasterBall) {
            player.playNotifySound(
                SoundEvents.UI_TOAST_CHALLENGE_COMPLETE,
                SoundSource.MASTER,
                1.0f,
                1.0f
            )
        }

        if (!player.inventory.add(rewardItem)) {
            player.drop(rewardItem, false)
        }

        val messageColor = if (isMasterBall) ChatFormatting.GOLD else ChatFormatting.AQUA

        player.sendSystemMessage(
            Component.literal("")
                .append(Component.literal(giverName).withStyle(messageColor))
                .append(Component.literal(" gave you a gift: ").withStyle(messageColor))
                .append(Component.literal("x$count ").withStyle(messageColor))
                .append(itemNameComponent.withStyle(messageColor).withStyle { it.withBold(isMasterBall) })
                .append(Component.literal("!").withStyle(messageColor))
        )
    }

    private fun findCapturedQuestGiver(player: ServerPlayer, questObj: JsonObject): Pokemon? {
        if (questObj.get("giverCaptured")?.takeIf { it.isJsonPrimitive }?.asBoolean != true) return null
        val targetIdStr = questObj.get("giverPokemonUuid")?.takeIf { it.isJsonPrimitive }?.asString
            ?: questObj.get("giverUuid")?.takeIf { it.isJsonPrimitive }?.asString
            ?: return null
        val targetUuid = runCatching { UUID.fromString(targetIdStr) }.getOrNull() ?: return null
        return PokemonQuery.getAllPokemon(player).firstOrNull { it.uuid == targetUuid }
            ?: Cobblemon.storage.getPC(player).firstOrNull { it.uuid == targetUuid }
    }

    fun scheduleValidateQuestGiversOnPlayerJoin(server: MinecraftServer, player: ServerPlayer) {
        val playerUuid = player.uuid
        vito.cobblebrain.engine.TickManager.schedule(60) {
            val livePlayer = server.playerList.getPlayer(playerUuid) ?: return@schedule
            if (livePlayer.isRemoved || !livePlayer.connection.isAcceptingMessages) return@schedule
            val notifiedActive = mutableSetOf<String>()
            val needsRetry = validateQuestGiversOnPlayerJoin(server, livePlayer, allowDefer = true, notifiedActive = notifiedActive)
            if (needsRetry) {
                vito.cobblebrain.engine.TickManager.schedule(80) {
                    val retryPlayer = server.playerList.getPlayer(playerUuid) ?: return@schedule
                    if (retryPlayer.isRemoved || !retryPlayer.connection.isAcceptingMessages) return@schedule
                    validateQuestGiversOnPlayerJoin(server, retryPlayer, allowDefer = false, notifiedActive = notifiedActive)
                }
            }
        }
    }

    fun validateQuestGiversOnPlayerJoin(
        server: MinecraftServer,
        player: ServerPlayer,
        allowDefer: Boolean = false,
        notifiedActive: MutableSet<String> = mutableSetOf()
    ): Boolean {
        val data = CobblebrainWorldSave.data
        if (!data.has("quests")) return false

        val questsRoot = data.getAsJsonObject("quests")

        val abandonedArray = questsRoot.getAsJsonArray("abandoned") ?: JsonArray().also {
            questsRoot.add("abandoned", it)
        }

        val playerChunk = player.chunkPosition()
        val radius = 3
        val playerLevel = player.serverLevel()
        var deferredAny = false

        // Validate secondary quests
        val secondaryArray = questsRoot.getAsJsonArray("active_secondary")
        if (secondaryArray != null) {
            val iterator = secondaryArray.iterator()
            while (iterator.hasNext()) {
                val questObj = iterator.next().asJsonObject
                if (!questObj.has("status") || !questObj.has("ownerUuid") || !questObj.has("giverUuid")) continue
                if (questObj.get("status").asString != "IN_PROGRESS") continue
                if (questObj.get("ownerUuid").asString != player.uuid.toString()) continue

                val giverUuidStr = questObj.get("giverUuid").asString
                if (findCapturedQuestGiver(player, questObj) != null) {
                    if (notifiedActive.add(giverUuidStr)) {
                        val giverName = CobblebrainWorldSave.getGiverNameFromQuest(questObj)
                        player.sendSystemMessage(Component.translatable("cobblebrain.quest.still_active", giverName).withStyle(ChatFormatting.GREEN))
                    }
                    continue
                }

                val giverUuid = try { UUID.fromString(giverUuidStr) } catch (e: Exception) { continue }
                val giverEntity = server.allLevels.firstNotNullOfOrNull { it.getEntity(giverUuid) }

                if (giverEntity is PokemonEntity && giverEntity.level() == playerLevel) {
                    val giverChunk = giverEntity.chunkPosition()
                    val dx = giverChunk.x - playerChunk.x
                    val dz = giverChunk.z - playerChunk.z
                    if (kotlin.math.abs(dx) <= radius && kotlin.math.abs(dz) <= radius && playerLevel.hasChunk(giverChunk.x, giverChunk.z)) {
                        CobblebrainWorldSave.startFollowingPlayer(giverEntity, player)
                        if (notifiedActive.add(giverUuidStr)) {
                            val giverName = giverEntity.pokemon.nickname?.string ?: giverEntity.pokemon.species.resourceIdentifier.path
                            player.sendSystemMessage(Component.translatable("cobblebrain.quest.still_active", giverName).withStyle(ChatFormatting.GREEN))
                        }
                        continue
                    }
                }

                if (allowDefer) {
                    deferredAny = true
                    continue
                }

                iterator.remove()
                questObj.addProperty("status", "ENF")
                abandonedArray.add(questObj)
                player.sendSystemMessage(Component.translatable("cobblebrain.quest.abandoned.entity_not_found").withStyle(ChatFormatting.YELLOW))
            }
        }

        // Validate story quest
        val storyObj = questsRoot.getAsJsonObject("active_story")
        if (storyObj != null && storyObj.has("status") && storyObj.get("status").asString == "IN_PROGRESS" &&
            storyObj.has("ownerUuid") && storyObj.get("ownerUuid").asString == player.uuid.toString()) {
            val giverUuid = try { UUID.fromString(storyObj.get("giverUuid").asString) } catch (e: Exception) { null }
            val giverEntity = giverUuid?.let { id -> server.allLevels.firstNotNullOfOrNull { it.getEntity(id) } }
            if (giverEntity !is PokemonEntity && findCapturedQuestGiver(player, storyObj) == null) {
                if (allowDefer) {
                    deferredAny = true
                } else {
                    storyObj.addProperty("status", "ENF")
                    abandonedArray.add(storyObj)
                    questsRoot.add("active_story", JsonObject())
                    player.sendSystemMessage(Component.translatable("cobblebrain.quest.story_abandoned").withStyle(ChatFormatting.YELLOW))
                }
            }
        }

        CobblebrainWorldSave.save()
        return deferredAny
    }

    fun validateItemQuests(server: MinecraftServer) {
        val questsObj = CobblebrainWorldSave.data.getAsJsonObject("quests") ?: return
        val storyObj = questsObj.getAsJsonObject("active_story") ?: JsonObject()
        val secondaryArray = questsObj.getAsJsonArray("active_secondary") ?: JsonArray()

        // Collect quests from both slots
        val allActive = mutableListOf<JsonObject>()
        if (storyObj.get("type")?.takeIf { it.isJsonPrimitive }?.asString == "ITEM") allActive.add(storyObj)
        secondaryArray.mapNotNull { it.takeIf { el -> el.isJsonObject }?.asJsonObject }
            .filterTo(allActive) { it.get("type")?.takeIf { el -> el.isJsonPrimitive }?.asString == "ITEM" }

        val quests = allActive.filter { it.get("status")?.takeIf { el -> el.isJsonPrimitive }?.asString == "IN_PROGRESS" }

        quests.forEach { questObj ->
            val giverUuidStr = questObj.get("giverUuid")?.takeIf { it.isJsonPrimitive }?.asString ?: return@forEach
            val ownerUuidStr = questObj.get("ownerUuid")?.takeIf { it.isJsonPrimitive }?.asString ?: return@forEach
            val giverUuid = runCatching { UUID.fromString(giverUuidStr) }.getOrNull() ?: return@forEach
            val ownerUuid = runCatching { UUID.fromString(ownerUuidStr) }.getOrNull() ?: return@forEach

            val target = questObj.get("target")?.takeIf { it.isJsonPrimitive }?.asString ?: return@forEach
            val amount = questObj.get("amount")?.takeIf { it.isJsonPrimitive }?.asInt ?: return@forEach

            val player = server.playerList.getPlayer(ownerUuid) ?: return@forEach
            val giverEntity = (server.allLevels.firstNotNullOfOrNull { it.getEntity(giverUuid) } as? PokemonEntity)
                ?: findCapturedQuestGiver(player, questObj)?.entity
                ?: return@forEach
            val level = giverEntity.level() as ServerLevel

            val nearbyItems = level.getEntitiesOfClass(
                ItemEntity::class.java,
                giverEntity.boundingBox.inflate(5.0)
            )

            val collected = nearbyItems
                .filter { BuiltInRegistries.ITEM.getKey(it.item.item).path == target }
                .sumOf { it.item.count }
            
            questObj.addProperty("collected", collected)

            if (collected >= amount) {
                var remaining = amount
                val matchingItems = nearbyItems
                    .filter { BuiltInRegistries.ITEM.getKey(it.item.item).path == target }

                for (itemEntity in matchingItems) {
                    if (remaining <= 0) break

                    val stack = itemEntity.item
                    val removeAmount = minOf(stack.count, remaining)

                    stack.shrink(removeAmount)
                    remaining -= removeAmount

                    if (stack.isEmpty) {
                        itemEntity.discard()
                    } else {
                        itemEntity.item = stack.copy()
                    }
                }

                println("[DEBUG] Removed $amount $target from ground")

                // Storage sounds
                player.level().playSound(
                    null,
                    giverEntity.blockPosition(),
                    SoundEvents.ITEM_PICKUP,
                    SoundSource.PLAYERS,
                    0.8f,
                    0.9f
                )

                player.level().playSound(
                    null,
                    giverEntity.blockPosition(),
                    SoundEvents.CHEST_CLOSE,
                    SoundSource.PLAYERS,
                    0.5f,
                    1.1f
                )

                CobblebrainWorldSave.moveQuest(
                    ownerUuid.toString(),
                    giverUuid.toString(),
                    "ITEM",
                    "COMPLETED"
                )

                val giverName =
                    giverEntity.pokemon.nickname?.string
                        ?: giverEntity.pokemon.species.resourceIdentifier.path

                player.sendSystemMessage(
                    Component.translatable("cobblebrain.quest.item_success", target, giverName)
                        .withStyle(ChatFormatting.GREEN, ChatFormatting.BOLD)
                )
                
                adjustKarma(player, giverName, 2)
                giveReward(player, giverName)
                giveQuestXp(player, questObj)

                if (!OfflinePlayers.isOffline(player.uuid)) {
                    val prompt = buildPrompt(
                        player,
                        PokemonQuery.findActivePokemon(player),
                        "IMPORTANT: Mission concluded! $giverName thanks the player for bringing the $amount $target(s)!"
                    )
                    isWaitingForQuestResponse[player.uuid] = true
                    questResponseTimeout[player.uuid] = level.server.tickCount.toLong() + 600
                    sendToPlayer?.invoke(player, prompt)
                }
            }
        }
    }

    fun handleQuestTick(player: ServerPlayer, quest: JsonObject) {
        val type = quest.get("type")?.asString ?: return
        when (type) {
            "TREASURE" -> handleTreasureQuestTick(player, quest)
            "BATTLE" -> handleBattleQuestTick(player, quest)
        }
    }

    fun handleBattleQuestTick(player: ServerPlayer, quest: JsonObject) {
        val level = player.serverLevel()
        if (level.server.tickCount % 40 != 0) return
        if (quest.get("battleDefeated")?.takeIf { it.isJsonPrimitive }?.asBoolean == true) return

        val inBattle = BattleRegistry.getBattleByParticipatingPlayer(player) != null
        if (!inBattle && quest.get("battleStarted")?.takeIf { it.isJsonPrimitive }?.asBoolean == true) {
            quest.addProperty("battleStarted", false)
        }

        val currentDim = level.dimension().location().toString()
        val savedDim = quest.get("targetDimension")?.asString
        if (savedDim != null && savedDim != currentDim) return

        val targetSpecies = quest.get("targetSpecies")?.asString?.takeIf { it.isNotBlank() } ?: return
        val targetUuidStr = quest.get("targetEntityUuid")?.asString
        val existingTarget = targetUuidStr?.let {
            try {
                level.getEntity(UUID.fromString(it)) as? PokemonEntity
            } catch (_: Exception) {
                null
            }
        }

        if (existingTarget != null && existingTarget.isAlive && !existingTarget.isRemoved) {
            val newX = existingTarget.blockX
            val newY = existingTarget.blockY
            val newZ = existingTarget.blockZ
            if (quest.get("targetX")?.takeIf { it.isJsonPrimitive }?.asInt != newX ||
                quest.get("targetY")?.takeIf { it.isJsonPrimitive }?.asInt != newY ||
                quest.get("targetZ")?.takeIf { it.isJsonPrimitive }?.asInt != newZ
            ) {
                quest.addProperty("targetX", newX)
                quest.addProperty("targetY", newY)
                quest.addProperty("targetZ", newZ)
            }
            if (!existingTarget.isCurrentlyGlowing) {
                existingTarget.setGlowingTag(true)
            }
            if (!existingTarget.hasEffect(net.minecraft.world.effect.MobEffects.GLOWING)) {
                existingTarget.addEffect(
                    net.minecraft.world.effect.MobEffectInstance(
                        net.minecraft.world.effect.MobEffects.GLOWING,
                        999999,
                        0,
                        false,
                        false
                    )
                )
            }
            return
        }

        // If player is currently in a battle, wait until battle resolves before considering a respawn
        if (inBattle) return

        // If we had a saved target in an unloaded chunk, don't duplicate it while chunk is unloaded
        val hasSavedCoords = quest.has("targetX") && quest.has("targetY") && quest.has("targetZ")
        if (targetUuidStr != null && hasSavedCoords) {
            val savedPos = BlockPos(
                quest.get("targetX").asInt,
                quest.get("targetY").asInt,
                quest.get("targetZ").asInt
            )
            if (!level.isLoaded(savedPos)) return
        }

        val giverUuid = quest.get("giverUuid")?.asString?.let {
            try { UUID.fromString(it) } catch (_: Exception) { null }
        }
        val targetLevel = quest.get("targetLevel")?.asInt
            ?: ((PokemonQuery.findActivePokemon(player).maxOfOrNull { it.level } ?: 20) + 3)

        val respawned = CobblebrainWorldSave.spawnBattleQuestTarget(level, player, giverUuid, targetSpecies, targetLevel)
        if (respawned != null) {
            quest.addProperty("targetEntityUuid", respawned.uuid.toString())
            quest.addProperty("targetDimension", currentDim)
            quest.addProperty("targetX", respawned.blockX)
            quest.addProperty("targetY", respawned.blockY)
            quest.addProperty("targetZ", respawned.blockZ)
            CobblebrainWorldSave.save()
        }
    }

    private fun teleportTreasureGiverToBarrel(
        level: ServerLevel,
        player: ServerPlayer,
        quest: JsonObject,
        barrelPos: BlockPos
    ) {
        val giverUuidStr = quest.get("giverUuid")?.takeIf { it.isJsonPrimitive }?.asString ?: return
        val giver = CobblebrainWorldSave.followers[giverUuidStr]?.first
            ?.takeIf { it.isAlive && !it.isRemoved && it.level() == level }
            ?: try {
                level.getEntity(UUID.fromString(giverUuidStr)) as? PokemonEntity
            } catch (_: Exception) {
                null
            }?.takeIf { it.isAlive && !it.isRemoved && it.level() == level }
            ?: return

        fun isSafeStandPos(pos: BlockPos): Boolean {
            if (pos.y <= level.minBuildHeight + 1 || pos.y >= level.maxBuildHeight - 2) return false
            val below = level.getBlockState(pos.below())
            if (below.isAir || !below.fluidState.isEmpty) return false
            val at = level.getBlockState(pos)
            val above = level.getBlockState(pos.above())
            return at.fluidState.isEmpty &&
                above.fluidState.isEmpty &&
                at.getCollisionShape(level, pos).isEmpty &&
                above.getCollisionShape(level, pos.above()).isEmpty
        }

        val offsets = arrayOf(
            2 to 0, -2 to 0, 0 to 2, 0 to -2,
            2 to 2, -2 to 2, 2 to -2, -2 to -2,
            1 to 0, -1 to 0, 0 to 1, 0 to -1
        )
        var targetPos: BlockPos? = null
        for ((dx, dz) in offsets) {
            val cx = barrelPos.x + dx
            val cz = barrelPos.z + dz
            val surfaceY = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, cx, cz)
            val candidates = listOf(
                BlockPos(cx, surfaceY, cz),
                BlockPos(cx, barrelPos.y, cz),
                BlockPos(cx, barrelPos.y + 1, cz)
            )
            val valid = candidates.firstOrNull {
                kotlin.math.abs(it.y - barrelPos.y) <= 4 && isSafeStandPos(it)
            }
            if (valid != null) {
                targetPos = valid
                break
            }
        }

        if (vito.cobblebrain.sensors.isPokemonEntitySleeping(giver)) {
            vito.cobblebrain.sensors.stopRestAndSleep(giver.pokemon, giver, level.server)
        }
        giver.navigation.stop()
        val destX = (targetPos?.x ?: barrelPos.x) + 0.5
        val destY = (targetPos?.y ?: (barrelPos.y + 1)).toDouble()
        val destZ = (targetPos?.z ?: barrelPos.z) + 0.5
        giver.teleportTo(destX, destY, destZ)
        giver.lookAt(player, 30f, 30f)
    }

    fun handleTreasureQuestTick(player: ServerPlayer, quest: JsonObject) {
        val tx = quest.get("targetX")?.takeIf { it.isJsonPrimitive }?.asInt ?: return
        var ty = quest.get("targetY")?.takeIf { it.isJsonPrimitive }?.asInt ?: return
        val tz = quest.get("targetZ")?.takeIf { it.isJsonPrimitive }?.asInt ?: return
        val spawned = quest.get("spawned")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: true
        val level = player.serverLevel()

        // Lazy Spawning: when player is within 60 blocks, calculate safe ground Y and spawn barrel
        if (!spawned) {
            val approxDistance = kotlin.math.abs(player.blockX - tx) + kotlin.math.abs(player.blockZ - tz)
            if (approxDistance <= 60) {
                val surfaceY = level.getHeight(Heightmap.Types.WORLD_SURFACE, tx, tz)
                ty = if (surfaceY > level.minBuildHeight) surfaceY else player.blockY
                
                val barrelPos = BlockPos(tx, ty, tz)
                level.setBlock(barrelPos, Blocks.BARREL.defaultBlockState(), 3)
                val barrelEntity = level.getBlockEntity(barrelPos) as? net.minecraft.world.level.block.entity.BarrelBlockEntity
                if (barrelEntity != null) {
                    val rand = java.util.Random()
                    val lootItems = listOf(
                        Items.STICK, Items.APPLE, Items.WHEAT_SEEDS, Items.OAK_SAPLING, 
                        Items.SWEET_BERRIES, Items.COAL, Items.FLINT, Items.BONE
                    )
                    val itemCount = rand.nextInt(4) + 3
                    for (i in 0 until itemCount) {
                        val slot = rand.nextInt(barrelEntity.containerSize)
                        val stack = ItemStack(lootItems.random(), rand.nextInt(3) + 1)
                        barrelEntity.setItem(slot, stack)
                    }
                }

                quest.addProperty("targetY", ty)
                quest.addProperty("spawned", true)
                CobblebrainWorldSave.save()
            } else {
                return // Still too far, barrel not spawned yet
            }
        }

        val pos = BlockPos(tx, ty, tz)
        val distance = player.blockPosition().distManhattan(pos)

        // 1. Visual effect: Particle circle on surface when nearby
        if (distance < 30) {
            // Draw particle circle every 2 ticks to save performance
            if (player.tickCount % 2 == 0) {
                val radius = 4.0
                for (i in 0 until 8) {
                    val angle = i * Math.PI * 2 / 8
                    val px = tx + 0.5 + kotlin.math.cos(angle) * radius
                    val pz = tz + 0.5 + kotlin.math.sin(angle) * radius
                    // Get ground height at particle position
                    val py = level.getHeight(Heightmap.Types.WORLD_SURFACE, px.toInt(), pz.toInt()).toDouble()
                    
                    level.sendParticles(
                        ParticleTypes.HAPPY_VILLAGER,
                        px, py + 0.2, pz,
                        1, 0.0, 0.1, 0.0, 0.02
                    )
                }
            }
            
            val scanned = quest.get("scanned")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false
            if (!scanned && distance < 15) {
                quest.addProperty("scanned", true)
                CobblebrainWorldSave.save()
                player.sendSystemMessage(Component.translatable("cobblebrain.quest.barrel_found").withStyle(ChatFormatting.AQUA))
                teleportTreasureGiverToBarrel(level, player, quest, pos)
            }
        }

        // 2. Check completion (if player OPENS barrel)
        if (distance <= 4.5) {
            val level = player.serverLevel()
            val state = level.getBlockState(pos)
            
            // Check if block is a barrel and in OPEN state
            val isOpen = state.block == Blocks.BARREL && state.getValue(net.minecraft.world.level.block.BarrelBlock.OPEN)

            if (isOpen) {
                val giverUuid = quest.get("giverUuid").asString
                val giverName = CobblebrainWorldSave.getGiverNameFromQuest(quest)

                // Get items from barrel
                val itemsList = mutableListOf<String>()
                val barrelEntity = level.getBlockEntity(pos) as? net.minecraft.world.level.block.entity.BarrelBlockEntity
                if (barrelEntity != null) {
                    for (i in 0 until barrelEntity.containerSize) {
                        val stack = barrelEntity.getItem(i)
                        if (!stack.isEmpty) {
                            val itemName = stack.item.descriptionId.split(".").last().replace("_", " ")
                            itemsList.add("${stack.count}x $itemName")
                        }
                    }
                }
                val itemsStr = if (itemsList.isEmpty()) "nothing (it was empty!)" else itemsList.joinToString(", ")
                
                if (!OfflinePlayers.isOffline(player.uuid)) {
                    bringQuestGiverNearPlayer(player, quest)
                }

                player.sendSystemMessage(
                    Component.translatable("cobblebrain.quest.treasure_success", giverName)
                        .withStyle(ChatFormatting.GREEN, ChatFormatting.BOLD)
                )

                CobblebrainWorldSave.moveQuest(player.uuid.toString(), giverUuid, "TREASURE", "COMPLETED")
                adjustKarma(player, giverName, 3) // Gain 3 karma for finding treasure
                giveQuestXp(player, quest)

                if (!OfflinePlayers.isOffline(player.uuid)) {
                    val ativos = PokemonQuery.findActivePokemon(player)
                    val prompt = buildPrompt(player, ativos, "IMPORTANT: ${player.name.string} has successfully found the item storage and completed $giverName's treasure quest! Inside, they found: $itemsStr. $giverName should talk about the items found and thank the player!")
                    isWaitingForQuestResponse[player.uuid] = true
                    questResponseTimeout[player.uuid] = level.server.tickCount.toLong() + 600
                    sendToPlayer?.invoke(player, prompt)
                }
                
                // Mark to despawn after 1 tick
                pendingBarrelRemovals[net.minecraft.core.GlobalPos.of(level.dimension(), pos)] = level.server.tickCount.toLong() + 1
            }
        }
    }

    fun onBlockBreak(player: ServerPlayer, pos: BlockPos, state: net.minecraft.world.level.block.state.BlockState) {
        // If barrel is being broken
        if (state.block == Blocks.BARREL) {
            val allSecondary = CobblebrainWorldSave.getSecondaryQuestsForAll()

            // Filter quests at this block
            val affectedQuests = mutableListOf<JsonObject>()
            for (i in 0 until allSecondary.size()) {
                val q = allSecondary.get(i).asJsonObject
                if (q.get("type").asString == "TREASURE" && q.get("status").asString == "IN_PROGRESS") {
                    val tx = q.get("targetX").asInt
                    val ty = q.get("targetY").asInt
                    val tz = q.get("targetZ").asInt
                    if (pos.x == tx && pos.y == ty && pos.z == tz) {
                        affectedQuests.add(q)
                    }
                }
            }

            affectedQuests.forEach { q ->
                val ownerUuid = q.get("ownerUuid").asString
                val giverUuid = q.get("giverUuid").asString
                val giverName = CobblebrainWorldSave.getGiverNameFromQuest(q)

                if (player.uuid.toString() == ownerUuid) {
                    // Owner broke their own treasure!
                    adjustKarma(player, giverName, -3)
                    
                    if (!OfflinePlayers.isOffline(player.uuid)) {
                        val ativos = PokemonQuery.findActivePokemon(player)
                        val prompt = buildPrompt(player, ativos, "IMPORTANT: ${player.name.string} has DESTROYED the item storage that was part of the quest! The pokemon is very upset! React to this destruction!")
                        isWaitingForQuestResponse[player.uuid] = true
                        questResponseTimeout[player.uuid] = player.server?.tickCount?.toLong()?.plus(600) ?: 0L
                        sendToPlayer?.invoke(player, prompt)
                    }
                    
                    CobblebrainWorldSave.failQuest(ownerUuid, giverUuid, "TREASURE")

                    player.sendSystemMessage(
                        Component.translatable("cobblebrain.quest.treasure_failed.self")
                            .withStyle(ChatFormatting.RED)
                    )
                } else {
                    // Another player broke it
                    val owner = player.server.playerList.getPlayer(UUID.fromString(ownerUuid))
                    if (owner != null) {
                        if (!OfflinePlayers.isOffline(owner.uuid)) {
                            val ativos = PokemonQuery.findActivePokemon(owner)
                            val prompt = buildPrompt(owner, ativos, "IMPORTANT: Someone else (not ${player.name.string}) has destroyed or stolen the item storage from the quest! React with shock and tell the player about it!")
                            isWaitingForQuestResponse[owner.uuid] = true
                            questResponseTimeout[owner.uuid] = owner.server?.tickCount?.toLong()?.plus(600) ?: 0L
                            sendToPlayer?.invoke(owner, prompt)
                        }
                        
                        CobblebrainWorldSave.failQuest(ownerUuid, giverUuid, "TREASURE")

                        owner.sendSystemMessage(
                            Component.translatable("cobblebrain.quest.treasure_failed.other")
                                .withStyle(ChatFormatting.RED)
                        )
                    } else {
                        // If owner is offline, fail quest in save data
                        CobblebrainWorldSave.failQuest(ownerUuid, giverUuid, "TREASURE")
                    }
                }
            }
        }
    }

    fun handleAdviceQuestResponse(player: ServerPlayer, giver: PokemonEntity?, response: String) {
        if (OfflinePlayers.isOffline(player.uuid)) return
        val quests = CobblebrainWorldSave.getActiveQuests(player)
        val quest = quests.firstOrNull { it.get("type").asString == "ADVICE" } ?: return

        val giverName = giver?.pokemon?.nickname?.string
            ?: giver?.pokemon?.species?.resourceIdentifier?.path
            ?: CobblebrainWorldSave.getGiverNameFromQuest(quest)

        val scoreRegex = Regex("""#SCORE:\s*([+-]?\d+)""")
        val match = scoreRegex.find(response)
        
        if (match != null) {
            val change = match.groupValues[1].toInt()
            println("[DEBUG] ADVICE Score match found: $change")
            
            val currentPoints = quest.get("points")?.asInt ?: 0
            val newPoints = currentPoints + change
            quest.addProperty("points", newPoints)
            
            player.sendSystemMessage(
                Component.translatable("cobblebrain.quest.advice_update", giverName)
                    .append(Component.translatable("cobblebrain.quest.advice_points", "${if (change >= 0) "+" else ""}$change").withStyle(if (change >= 0) ChatFormatting.GREEN else ChatFormatting.RED))
                    .append(Component.translatable("cobblebrain.quest.advice_total", newPoints))
                    .withStyle(ChatFormatting.YELLOW)
            )
            
            
            // Completion Check
            if (newPoints >= 5) {
                bringQuestGiverNearPlayer(player, quest)
                player.sendSystemMessage(
                    Component.translatable("cobblebrain.quest.advice_success", giverName)
                        .withStyle(ChatFormatting.GREEN, ChatFormatting.BOLD)
                )
                CobblebrainWorldSave.moveQuest(
                    player.uuid.toString(),
                    quest.get("giverUuid").asString,
                    "ADVICE",
                    "COMPLETED"
                )
                adjustKarma(player, giverName, 5)
                giveReward(player, giverName, isAdvice = true)
                giveQuestXp(player, quest)
                val ativos = PokemonQuery.findActivePokemon(player)
                val prompt = buildPrompt(
                    player,
                    ativos,
                    "IMPORTANT: Advice Quest Success! $giverName is very happy with ${player.name.string}'s advice, thanks them, and concludes the quest."
                )
                isWaitingForQuestResponse[player.uuid] = true
                questResponseTimeout[player.uuid] = player.server?.tickCount?.toLong()?.plus(600) ?: 0L
                sendToPlayer?.invoke(player, prompt)
            } else if (newPoints <= -5) {
                bringQuestGiverNearPlayer(player, quest)
                player.sendSystemMessage(
                    Component.translatable("cobblebrain.quest.advice_failed", giverName)
                        .withStyle(ChatFormatting.RED, ChatFormatting.BOLD)
                )
                CobblebrainWorldSave.moveQuest(
                    player.uuid.toString(),
                    quest.get("giverUuid").asString,
                    "ADVICE",
                    "ABANDONED"
                )
                adjustKarma(player, giverName, -5)
                val ativos = PokemonQuery.findActivePokemon(player)
                val prompt = buildPrompt(
                    player,
                    ativos,
                    "IMPORTANT: Advice Quest Failed! $giverName was offended or unconvinced by ${player.name.string}'s advice and ends the quest."
                )
                isWaitingForQuestResponse[player.uuid] = true
                questResponseTimeout[player.uuid] = player.server?.tickCount?.toLong()?.plus(600) ?: 0L
                sendToPlayer?.invoke(player, prompt)
            }
            
            CobblebrainWorldSave.save()
            syncQuests?.invoke(player)
        }
    }

    fun abandonQuest(player: ServerPlayer) {
        val secondaryQuests = CobblebrainWorldSave.getSecondaryQuests(player)
        if (secondaryQuests.isEmpty()) {
            player.sendSystemMessage(
                Component.translatable("cobblebrain.quest.no_active_to_abandon")
                    .withStyle(ChatFormatting.RED)
            )
            return
        }

        val quest = secondaryQuests.last()
        val giverUuid = quest.get("giverUuid").asString
        val type = quest.get("type").asString
        val giverName = CobblebrainWorldSave.getGiverNameFromQuest(quest)

        // 1. Remove follower if any
        val iterator = CobblebrainWorldSave.followers.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val triple = entry.value
            val pokemon = triple.first
            val questOwner = triple.second
            val goal = triple.third

            if (questOwner.uuid == player.uuid && pokemon.uuid.toString() == giverUuid) {
                MobBridge.removeGoal?.invoke(pokemon, goal)
                pokemon.navigation.stop()
                iterator.remove()
                discardSecondaryBubble(pokemon.uuid)
                println("[DEBUG] Follower removed for abandoned quest: $giverName")
            }
        }

        // 2. Move to abandoned in world save
        CobblebrainWorldSave.moveQuest(player.uuid.toString(), giverUuid, type, "ABANDONED")
        
        // 3. Set Pending Note for next prompt
        pendingQuestNote[player.uuid] = "The player recently ABANDONED a quest from $giverName."

        player.sendSystemMessage(
            Component.translatable("cobblebrain.quest.abandoned", giverName)
                .withStyle(ChatFormatting.YELLOW, ChatFormatting.BOLD)
        )

        // 4. Trigger AI Reaction
        if (!OfflinePlayers.isOffline(player.uuid)) {
            val ativos = PokemonQuery.findActivePokemon(player)
            val prompt = buildPrompt(
                player,
                ativos,
                "IMPORTANT: ${player.name.string} has just ABANDONED the quest given by $giverName!"
            )
            isWaitingForQuestResponse[player.uuid] = true
            questResponseTimeout[player.uuid] = player.server?.tickCount?.toLong()?.plus(600) ?: 0L
            sendToPlayer?.invoke(player, prompt)
        }
        
        syncQuests?.invoke(player)
    }

    fun resolveTargetEntity(
        player: ServerPlayer,
        targetName: String?,
        activePokemons: List<Pokemon>,
        nearbyWildEntities: List<PokemonEntity>,
        nearbyPastureEntities: List<PokemonEntity> = emptyList()
    ): LivingEntity? {
        if (targetName.isNullOrBlank()) return player

        val clean = targetName.trim().removePrefix(">").removePrefix("@").trim()
        val pName = player.name.string
        val preferredName = PlayerNicknameManager.get(player.uuid, pName)

        if (clean.equals("player", ignoreCase = true) ||
            clean.equals("trainer", ignoreCase = true) ||
            clean.equals("treinador", ignoreCase = true) ||
            clean.equals(pName, ignoreCase = true) ||
            clean.equals(player.scoreboardName, ignoreCase = true) ||
            clean.equals(preferredName, ignoreCase = true)
        ) {
            return player
        }

        val otherPlayer = player.server.playerList.players.firstOrNull {
            it.name.string.equals(clean, ignoreCase = true) ||
            it.scoreboardName.equals(clean, ignoreCase = true) ||
            PlayerNicknameManager.get(it.uuid, it.name.string).equals(clean, ignoreCase = true)
        }
        if (otherPlayer != null) return otherPlayer

        val targetPartyPoke = extractSpeakerPokemon(player, clean, activePokemons, nearbyWildEntities, nearbyPastureEntities)
        if (targetPartyPoke?.entity != null) return targetPartyPoke.entity

        val allNearbyEntities = nearbyPastureEntities + nearbyWildEntities
        val wildMatch = allNearbyEntities.firstOrNull { entity ->
            val p = entity.pokemon
            val eU4 = entity.uuid.toString().substring(0, 4)
            val pU4 = p.uuid.toString().substring(0, 4)
            val sName = p.species.name
            val sPath = p.species.resourceIdentifier.path
            val nName = p.nickname?.string
            clean.equals(eU4, ignoreCase = true) ||
            clean.equals(pU4, ignoreCase = true) ||
            clean.equals(sName, ignoreCase = true) ||
            clean.equals(sPath, ignoreCase = true) ||
            "${sName}_$eU4".equals(clean, ignoreCase = true) ||
            "${sPath}_$eU4".equals(clean, ignoreCase = true) ||
            "${sName}_$pU4".equals(clean, ignoreCase = true) ||
            (nName != null && (nName.equals(clean, ignoreCase = true) || "${nName}_$eU4".equals(clean, ignoreCase = true)))
        }
        if (wildMatch != null) return wildMatch

        return player
    }

    data class WildAttentionData(
        val entityUuid: UUID,
        val playerUuid: UUID,
        val targetEntityUuid: UUID? = null,
        var expireTick: Long
    )

    val activeWildAttentions = ConcurrentHashMap<UUID, WildAttentionData>()

    fun activateWildAttention(entity: PokemonEntity, player: ServerPlayer, currentTick: Long, targetEntity: LivingEntity? = null) {
        if (entity.pokemon.getOwnerUUID() != null) return
        if (!canApplyWildAttention(entity, player)) {
            activeWildAttentions.remove(entity.uuid)
            return
        }
        activeWildAttentions[entity.uuid] = WildAttentionData(
            entityUuid = entity.uuid,
            playerUuid = player.uuid,
            targetEntityUuid = if (targetEntity != null && targetEntity != player) targetEntity.uuid else null,
            expireTick = currentTick + 160L // 8 seconds (160 ticks)
        )
    }

    fun canApplyWildAttention(entity: PokemonEntity, player: ServerPlayer? = null): Boolean {
        if (!entity.isAlive || entity.isRemoved) return false

        // 1. Quests followers have higher priority
        if (CobblebrainWorldSave.followers.containsKey(entity.uuid.toString())) {
            return false
        }

        // 2. Battle and busy state have higher priority
        if (player != null && BattleRegistry.getBattleByParticipatingPlayerId(player.uuid) != null) {
            return false
        }
        if (entity.isBusy) {
            return false
        }

        // 3. Hostile / attacking / irritated state has higher priority
        if (entity.target != null || entity.isAggressive) {
            return false
        }
        if (CommandState.activeCommands[entity.uuid] == "hostile") {
            return false
        }
        if (CommandState.isWildIrritated(entity.uuid)) {
            return false
        }

        return true
    }

    fun clearWildAttention(entityUuid: UUID) {
        activeWildAttentions.remove(entityUuid)
    }

    fun tickWildAttention(server: MinecraftServer) {
        if (activeWildAttentions.isEmpty()) return
        val currentTick = server.tickCount.toLong()

        val iterator = activeWildAttentions.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val data = entry.value

            // 1. Timeout expired (8 seconds)
            if (currentTick >= data.expireTick) {
                val entity = server.allLevels.firstNotNullOfOrNull { it.getEntity(data.entityUuid) as? PokemonEntity }
                entity?.navigation?.stop()
                iterator.remove()
                continue
            }

            // 2. Online player check
            val player = server.playerList.getPlayer(data.playerUuid)
            if (player == null || !player.isAlive || player.isRemoved) {
                val entity = server.allLevels.firstNotNullOfOrNull { it.getEntity(data.entityUuid) as? PokemonEntity }
                entity?.navigation?.stop()
                iterator.remove()
                continue
            }

            // 3. Entity check
            val entity = player.serverLevel().getEntity(data.entityUuid) as? PokemonEntity
                ?: server.allLevels.firstNotNullOfOrNull { it.getEntity(data.entityUuid) as? PokemonEntity }

            if (entity == null || !entity.isAlive || entity.isRemoved) {
                iterator.remove()
                continue
            }

            if (entity.level() != player.level()) {
                entity.navigation.stop()
                iterator.remove()
                continue
            }

            // 4. Priority behavior check (battle, quest follower, hostility)
            if (!canApplyWildAttention(entity, player)) {
                entity.navigation.stop()
                iterator.remove()
                continue
            }

            // 5. Distance check: if player naturally walks away (> 16 blocks), end attention
            val targetEntity = if (data.targetEntityUuid != null) {
                player.serverLevel().getEntity(data.targetEntityUuid) as? LivingEntity
                    ?: server.allLevels.firstNotNullOfOrNull { it.getEntity(data.targetEntityUuid) as? LivingEntity }
            } else null

            if (data.targetEntityUuid != null && (targetEntity == null || !targetEntity.isAlive || targetEntity.isRemoved)) {
                entity.navigation.stop()
                iterator.remove()
                continue
            }

            val focusTarget: LivingEntity = targetEntity ?: player
            val dist = entity.distanceTo(focusTarget)
            if (dist > 16.0f) {
                entity.navigation.stop()
                iterator.remove()
                continue
            }

            // 6. Movement / Look behavior
            if (targetEntity != null) {
                if (dist > 3.5f) {
                    if (entity.navigation.isDone || server.tickCount % 10 == 0) {
                        entity.navigation.moveTo(targetEntity, 0.85)
                    }
                } else {
                    if (!entity.navigation.isDone) {
                        entity.navigation.stop()
                    }
                }
                entity.lookControl.setLookAt(targetEntity, 30f, 30f)
                entity.lookAt(targetEntity, 30f, 30f)

                val dx = targetEntity.x - entity.x
                val dz = targetEntity.z - entity.z
                val angle = (toDegrees(atan2(dz, dx)) - 90.0).toFloat()
                entity.yHeadRot = angle
                entity.yHeadRotO = angle
                entity.yBodyRot = angle
                entity.yRot = angle
            } else if (dist > 4.0f) {
                // Far from player: walk closer
                if (entity.navigation.isDone || server.tickCount % 10 == 0) {
                    entity.navigation.moveTo(player, 0.85)
                }
                entity.lookControl.setLookAt(player, 30f, 30f)
            } else {
                // Near player: stop and face the player
                if (!entity.navigation.isDone) {
                    entity.navigation.stop()
                }
                entity.lookControl.setLookAt(player, 30f, 30f)
                entity.lookAt(player, 30f, 30f)

                val dx = player.x - entity.x
                val dz = player.z - entity.z
                val angle = (toDegrees(atan2(dz, dx)) - 90.0).toFloat()
                entity.yHeadRot = angle
                entity.yHeadRotO = angle
                entity.yBodyRot = angle
                entity.yRot = angle
            }
        }
    }

    // Reapplies gaze every tick while focus lasts (isolated per player)
    private fun maintainLookAt(server: MinecraftServer) {
        val now = server.tickCount.toLong()
        val iterator = socialGazeByPlayer.entries.iterator()
        while (iterator.hasNext()) {
            val (_, state) = iterator.next()
            val speakerEntity = state.speaker.entity
            if (speakerEntity == null || !speakerEntity.isAlive || speakerEntity.isRemoved || now > state.untilTick) {
                iterator.remove()
                continue
            }

            val target = state.target
            if (target != null && target.isAlive && target.level() == speakerEntity.level()) {
                val dx = target.x - speakerEntity.x
                val dz = target.z - speakerEntity.z
                val angle = (toDegrees(atan2(dz, dx)) - 90).toFloat()
                speakerEntity.yHeadRot = angle
                speakerEntity.yHeadRotO = angle
            }

            state.viewers.forEach { viewer ->
                val viewerEntity = viewer.entity ?: return@forEach
                if (!viewerEntity.isAlive || viewerEntity.level() != speakerEntity.level()) return@forEach

                val dx = speakerEntity.x - viewerEntity.x
                val dz = speakerEntity.z - viewerEntity.z
                val angle = (toDegrees(atan2(dz, dx)) - 90).toFloat()

                // Rotate head only, body remains free
                viewerEntity.yHeadRot = angle
                viewerEntity.yHeadRotO = angle
            }
        }
    }

    private fun formatPokemonStatus(p: Pokemon): String? {
        val raw = p.status?.status?.name?.path?.lowercase() ?: return null
        return when (raw) {
            "poison" -> "Poisoned"
            "badly_poison", "badly_poisoned", "toxic" -> "Badly Poisoned"
            "burn" -> "Burned"
            "paralysis" -> "Paralyzed"
            "sleep" -> "Asleep"
            "freeze", "frozen" -> "Frozen"
            "", "none" -> null
            else -> raw.replace("_", " ").replaceFirstChar { it.uppercase() }
        }
    }

    fun selectRecommendedTopics(
        player: ServerPlayer,
        context: WorldContext,
        activePokemon: List<Pokemon>,
        recentEvents: List<String>,
        memories: List<Memory>
    ): List<String> {
        val categoryLines = mutableListOf<String>()

        // 1. Recent Events (Grouped, clean)
        if (recentEvents.isNotEmpty()) {
            val cleanEvents = recentEvents.map { raw ->
                if (raw.startsWith("[") && raw.contains("] ")) {
                    raw.substringAfter("] ").trim()
                } else {
                    raw.trim()
                }
            }.filter { it.isNotBlank() }

            if (cleanEvents.isNotEmpty()) {
                val pickedEvents = cleanEvents.shuffled().take(2)
                categoryLines += "Recent Events: ${pickedEvents.joinToString("; ")}"
            }
        }

        // 2. Shared Memories (Grouped)
        if (memories.isNotEmpty()) {
            val memoryTexts = memories.map { it.memory.trim() }.filter { it.isNotBlank() }.distinct()
            if (memoryTexts.isNotEmpty()) {
                val pickedMemories = memoryTexts.shuffled().take(2)
                categoryLines += "Shared Memories: ${pickedMemories.joinToString("; ")}"
            }
        }

        // 3. Environment & Physical Needs (Grouped)
        val envItems = mutableListOf<String>()
        when (context.weather) {
            "rain" -> {
                val sensory = context.sensoryData
                if (sensory.isDirectlyRainingOnPlayer) {
                    envItems += "the heavy rain falling directly on you and getting wet"
                } else if (sensory.isSheltered) {
                    envItems += "the comforting shelter protecting everyone while listening to the rain pouring outside"
                }
            }
            "thunderstorm" -> {
                val sensory = context.sensoryData
                if (sensory.isDirectlyRainingOnPlayer) {
                    envItems += "the intense thunderstorm, rain soaking you, loud thunder, and lightning flashes"
                } else if (sensory.isSheltered) {
                    envItems += "the safe shelter protecting everyone from the heavy storm raging outside"
                } else {
                    envItems += "the distant thunder rumbling and lightning flashes"
                }
            }
        }
        when (context.timeLabel) {
            "night", "before dawn" -> envItems += "the late night hours and darkness settling in"
            "sunrise", "morning" -> envItems += "the morning sunrise and the start of a new day"
            "near noon", "afternoon" -> envItems += "the bright midday sun and daytime atmosphere"
            "sunset" -> envItems += "the sun setting and twilight approaching"
        }
        when (context.dimension) {
            "Nether" -> envItems += "the intense heat, vast lava oceans, and Nether atmosphere"
            "The End" -> envItems += "the floating endstone islands, the void, and strange atmosphere of The End"
            else -> {
                val sensory = context.sensoryData
                if (sensory.structureName != null) {
                    envItems += "being inside ${sensory.structureName} and exploring the area"
                }
                when (context.terrainHint) {
                    "high in the sky" -> envItems += "being high up in the sky far above the ground below"
                    "inside a house" -> envItems += "the cozy interior of the room and feeling safely indoors"
                    "inside a cave" -> envItems += "the dark cavern, damp stone echoes, and underground surroundings"
                    "on a mountain" -> envItems += "the high mountain altitude, winds, and panoramic views"
                }
                val b = context.biome.lowercase()
                when {
                    b.contains("desert") -> envItems += "the vast desert dunes, intense heat, and dry blowing sand"
                    b.contains("snow") || b.contains("ice") || b.contains("frozen") -> envItems += "the freezing cold temperatures, snowfall, and icy ground"
                    b.contains("swamp") -> envItems += "the murky swamp waters, humid air, and thick mud"
                    b.contains("jungle") -> envItems += "the dense jungle canopy, high humidity, and exotic surroundings"
                    b.contains("ocean") || b.contains("beach") -> envItems += "the open ocean waters, coastal shoreline, and salty sea breeze"
                }
            }
        }
        context.sensoryData.notableBlocks.firstOrNull { it.contains("dragon_egg") }?.let {
            envItems += "the mysterious and powerful aura from the Dragon Egg nearby"
        }
        context.sensoryData.notableBlocks.firstOrNull { it.contains("diamond_ore") }?.let {
            envItems += "the exciting discovery of diamond ore nearby"
        }
        if (context.hostileMobs || context.nearbyMobs.isNotBlank()) {
            envItems += "noticing wild hostile monsters and danger lurking nearby"
        }
        val anyLowHealth = activePokemon.any { it.currentHealth.toFloat() / it.maxHealth.toFloat() < 0.5f }
        if (anyLowHealth) {
            envItems += "feeling physical fatigue and weariness"
        }

        val activeStatuses = activePokemon.mapNotNull { it.status?.status?.name?.path?.lowercase() }.toSet()
        if (activeStatuses.any { it in listOf("poison", "badly_poison", "badly_poisoned", "toxic") }) {
            envItems += "noticing the lingering sickness and discomfort of poison"
        }
        if ("burn" in activeStatuses) {
            envItems += "noticing the heat and stinging pain from a burn"
        }
        if ("paralysis" in activeStatuses) {
            envItems += "noticing the crackling sparks and stiff movement from paralysis"
        }
        if (activeStatuses.any { it in listOf("freeze", "frozen") }) {
            envItems += "noticing the thick frost and frozen ice on their body"
        }
        if ("sleep" in activeStatuses && !activePokemon.all { CommandState.activeCommands[it.uuid] in listOf("rest", "sit") }) {
            envItems += "noticing drowsiness or groggily waking up from sleep"
        }

        if (envItems.isNotEmpty()) {
            val pickedEnv = envItems.shuffled().take(2)
            categoryLines += "Environment & Needs: ${pickedEnv.joinToString("; ")}"
        }

        // 4. Team Dynamics & Routine (Grouped, Mandatory Fallback Pool)
        val teamBanterPool = listOf(
            "wondering where the trainer is leading the team next",
            "wanting to stretch their legs and run around to burn off energy",
            "playful teasing, joking, or nudging a teammate",
            "boasting playfully about their battle strength or a favorite move",
            "wondering what the trainer is doing",
            "showing loyalty and companionship, or a lack of it, towards the trainer"
        )
        val pickedTeam = teamBanterPool.shuffled().take(2)
        categoryLines += "Team Dynamics: ${pickedTeam.joinToString("; ")}"

        // 5. Quiet / Contemplative Thoughts (Chance Base: 5%, Favorable Conditions: 10%)
        val isFavorableCondition = context.timeLabel in listOf("night", "before dawn", "sunset") ||
                activePokemon.any { CommandState.activeCommands[it.uuid] in listOf("rest", "sit") || it.entity?.isSleeping == true } ||
                activePokemon.any { p -> p.types.any { t -> t.name.lowercase() in listOf("psychic", "dark", "ghost") } }

        val philosophicalChance = if (isFavorableCondition) 0.10 else 0.05
        if (Random.nextDouble() <= philosophicalChance) {
            val philosophicalTopics = listOf(
                "a quiet reflection about the environment/ambience",
                "an innocent, creature-like question about humans",
                "an innocent, creature-like question about other pokémon or mobs",
                "a fleeting, nostalgic thought about freedom",
                "wondering quietly what mysterious places exist",
                "expressing a deep fear/motivation"
            )
            categoryLines += "Quiet Thoughts: ${philosophicalTopics.random()}"
        }

        // Shuffle categories order to remain unpredictable
        return categoryLines.shuffled()
    }

    private fun runSocialTick(player: ServerPlayer) {
        if (OfflinePlayers.isOffline(player.uuid)) return
        // If player just sent a message, don't trigger spontaneous dialogue this tick
        if (justSentMessage[player.uuid] == true) {
            justSentMessage[player.uuid] = false
            return
        }

        // If player has pending messages, don't trigger spontaneous dialogue
        val playerMessages = scheduledMessages[player.uuid] ?: emptyList()
        if (playerMessages.isNotEmpty()) {
            return
        }


        val ativos = PokemonQuery.findActivePokemon(player).filter { p ->
            val name = p.nickname?.string?.takeIf { it.isNotBlank() } ?: p.species.name
            !PokemonQuery.isPokemonSleeping(p) && MemorySystem.loadPersonality(p.uuid.toString(), name).effectiveCanTalk
        }
        if (ativos.isEmpty()) return

        val now = player.server?.tickCount?.toLong() ?: 0L

        val chance = config.spontaneousDialogueChance

        if (Random.nextDouble() <= chance) {

            player.sendSystemMessage(
                Component.translatable("cobblebrain.team.thinking")
                    .withStyle(ChatFormatting.YELLOW)
            )

            // Update last conversation timestamp
            PlayerConversationState.update(player.uuid, now)

            val context = collectWorldContext(player)

            // Load recent events and real memories for participating Pokémon
            val activeUuids = ativos.map { it.uuid }.toSet()
            val recentEvents = RecentEventsSystem.getAndClearEvents(activeUuids.toList())

            val candidateMemories = ativos.flatMap { p ->
                val displayName = p.nickname?.string?.takeIf { it.isNotBlank() } ?: p.species.name
                MemorySystem.loadMemories(p.uuid.toString(), displayName)
            }
            val preferredMemories = candidateMemories.filter { it.isFavorite }.ifEmpty {
                candidateMemories.sortedByDescending { it.createdTick }.take(5)
            }

            val recommendedTopics = selectRecommendedTopics(player, context, ativos, recentEvents, preferredMemories)

            val prompt = buildPrompt(
                player,
                ativos,
                "",
                recommendedTopics = recommendedTopics
            )

            sendToPlayer?.invoke(player, prompt)
        }
    }


    fun playPokemonCry(pokemon: Pokemon, pitch: Float = 1.0f) {
        val entity = pokemon.entity ?: return
        val level = entity.level() as? ServerLevel ?: return
        val pos = entity.blockPosition()

        val cryId = ResourceLocation.fromNamespaceAndPath(
            "cobblemon",
            "pokemon.${pokemon.species.resourceIdentifier.path}.cry"
        )
        val cry = SoundEvent.createVariableRangeEvent(cryId)

        level.playSound(
            null,
            pos,
            cry,
            SoundSource.NEUTRAL,
            1.0f,
            pitch
        )
    }

    fun expressPokemon(pokemon: Pokemon, basePitch: Float = 1.0f, shouldJump: Boolean = true) {
        val entity = pokemon.entity ?: return
        val level = entity.level() as? ServerLevel ?: return

        // Random variation follows sentiment direction
        val randomOffset = when {
            basePitch > 1.0f -> Random.nextFloat() * 0.15f        // Always higher pitch if happy
            basePitch < 1.0f -> -(Random.nextFloat() * 0.15f)     // Always lower pitch if sad
            else -> Random.nextFloat() * 0.10f - 0.05f            // Centered if neutral
        }

        val variedPitch = (basePitch + randomOffset).coerceIn(0.6f, 1.4f)

        // Play cry with varied pitch
        playPokemonCry(pokemon, variedPitch)

        val isResting = vito.cobblebrain.sensors.isCobblemonPokemonResting(pokemon) ||
            CommandState.activeCommands[entity.uuid] in listOf("rest", "sit") ||
            PokemonQuery.isPokemonSleeping(pokemon) ||
            entity.isSleeping

        // Supports jumping for both AI and NoAI entities
        if (shouldJump && !isResting) {
            vito.cobblebrain.engine.StoryJumpManager.applyJump(entity)
        }

        // Particles only on emotional change (pitch != 1.0)
        val particleType = when {
            basePitch > 1.0f -> ParticleTypes.HEART
            basePitch < 1.0f -> ParticleTypes.ANGRY_VILLAGER
            else -> null
        }

        if (particleType != null) {
            level.sendParticles(
                particleType,
                entity.x, entity.y + entity.bbHeight / 2.0, entity.z,
                6,
                0.25, 0.35, 0.25,
                0.0
            )
        }
    }

    private fun generatePokemonAliases(
        player: ServerPlayer,
        pokemons: List<Pokemon>
    ) {
        val aliasMap = mutableMapOf<String, UUID>()
        val reverseMap = mutableMapOf<UUID, String>()

        val grouped = pokemons.groupBy {
            it.nickname?.string?.trim()
                ?.takeIf { name -> name.isNotBlank() }
                ?: it.species.name
        }

        grouped.forEach { (baseName, list) ->

            if (list.size == 1) {
                val pokemon = list.first()

                aliasMap[baseName] = pokemon.uuid
                reverseMap[pokemon.uuid] = baseName
            } else {

                list.forEachIndexed { index, pokemon ->

                    val alias = "$baseName#${index + 1}"

                    aliasMap[alias] = pokemon.uuid
                    reverseMap[pokemon.uuid] = alias
                }
            }
        }

        pokemonAliasMap[player.uuid] = aliasMap
        reversePokemonAliasMap[player.uuid] = reverseMap
    }

    private fun buildMemoryPromptSection(
        player: ServerPlayer,
        activePokemon: List<Pokemon>,
        context: WorldContext,
        moreText: String,
        forcedRelevantMemory: String?,
        selectedPasturePokemon: List<Pokemon> = emptyList()
    ): String {
        val keywords = moreText.lowercase()
            .split(Regex("[^a-zA-Z0-9áéíóúâêîôûãõç\\-]+"))
            .filter { it.length >= 3 }
            .toSet()

        val teamPokemon = activePokemon.filter { it.currentHealth > 0 && !PokemonQuery.isPokemonSleeping(it) }
        val activeUuidSet = activePokemon.map { it.uuid }.toSet()
        val pasturePokemon = selectedPasturePokemon.filter { it.currentHealth > 0 && !PokemonQuery.isPokemonSleeping(it) && it.uuid !in activeUuidSet }
        val excludedUuids = activeUuidSet + pasturePokemon.map { it.uuid }.toSet()
        val nearbyPokemon = context.nearbyPokemonEntities
            .filter { !it.isSleeping && !PokemonQuery.isPokemonSleeping(it.pokemon) }
            .map { it.pokemon }
            .filter { it.currentHealth > 0 && it.uuid !in excludedUuids }
        val participatingPokemon = (teamPokemon + pasturePokemon + nearbyPokemon).distinctBy { it.uuid }.take(10)
        val participantsUuids = participatingPokemon.map { it.uuid.toString() }.toSet()

        val pokemonCount = participatingPokemon.size.coerceAtLeast(1)
        val maxTotalCandidates = config.baseCandidateMemories + ((pokemonCount - 1) * 7)
        val quotaPerPokemon = maxTotalCandidates / pokemonCount

        val candidateMemoriesPerPoke = mutableMapOf<String, MutableList<Memory>>()
        participatingPokemon.forEach { p ->
            val displayName = p.nickname?.string?.takeIf { it.isNotBlank() } ?: p.species.name
            val loaded = MemorySystem.loadMemories(p.uuid.toString(), displayName)
            candidateMemoriesPerPoke[p.uuid.toString()] = loaded.toMutableList()
        }

        val allLoadedMemories = candidateMemoriesPerPoke.values.flatten()
        val allFavoriteMemories = allLoadedMemories.filter { it.isFavorite }

        val recentInteractions = serverLastInteractions[player.uuid] ?: emptyList()
        val currentTick = player.server.tickCount

        fun scoreMemory(m: Memory): Int {
            var score = 0
            val matchCount = m.keywords.count { it.lowercase() in keywords }
            score += matchCount

            val playerMsgWords = m.playerMessage.lowercase().split(Regex("[^a-zA-Z0-9áéíóúâêîôûãõç\\-]+")).filter { it.length >= 3 }.toSet()
            val playerMsgMatchCount = playerMsgWords.count { it in keywords }
            score += playerMsgMatchCount * 2

            val memoryWords = m.memory.lowercase().split(Regex("[^a-zA-Z0-9áéíóúâêîôûãõç\\-]+")).filter { it.length >= 3 }.toSet()
            val memoryMatchCount = memoryWords.count { it in keywords }
            score += memoryMatchCount

            val activeParticipantsCount = m.participants.count { it in participantsUuids }
            score += activeParticipantsCount * 2

            if (currentTick - m.createdTick < 100000) {
                score += 2
            }

            if (activeParticipantsCount > 1) {
                score += 1
            }

            val mWords = m.memory.lowercase().split(Regex("\\W+")).filter { it.length > 3 }.toSet()
            var overlapWithLastInteractions = false
            for (interaction in recentInteractions) {
                val interactionWords = interaction.lowercase().split(Regex("\\W+")).filter { it.length > 3 }.toSet()
                val intersection = mWords.intersect(interactionWords).size
                val union = mWords.union(interactionWords).size
                val jaccard = if (union > 0) intersection.toDouble() / union else 0.0
                if (jaccard > 0.5) {
                    overlapWithLastInteractions = true
                    break
                }

                val keywordsInInteraction = m.keywords.count { it in interaction.lowercase() }
                if (m.keywords.isNotEmpty() && keywordsInInteraction.toDouble() / m.keywords.size > 0.6) {
                    overlapWithLastInteractions = true
                    break
                }
            }

            if (overlapWithLastInteractions) {
                println("repetição detectada")
                score -= 10
            }

            return score
        }

        val selectedFavoriteMemories = allFavoriteMemories
            .map { it to scoreMemory(it) }
            .sortedWith(compareByDescending<Pair<Memory, Int>> { it.second }.thenByDescending { it.first.createdTick })
            .take(config.favoriteMemorySlots)
            .map { it.first }

        val recentMemoryKeys = getRecentMemoryKeys(player.uuid)
        val normalCandidateMemoriesPerPoke = candidateMemoriesPerPoke.mapValues { (pokeUuidStr, list) ->
            list.filter { !it.isFavorite && "$pokeUuidStr|${it.memory}" !in recentMemoryKeys }.toMutableList()
        }

        val equalizedCandidates = mutableListOf<Pair<Memory, Int>>()
        val leftoverMemories = mutableListOf<Pair<Memory, Int>>()

        normalCandidateMemoriesPerPoke.values.forEach { pokeMemories ->
            val sorted = pokeMemories.map { it to scoreMemory(it) }
                .sortedWith(compareByDescending<Pair<Memory, Int>> { it.second }.thenByDescending { it.first.createdTick })

            val taken = sorted.take(quotaPerPokemon)
            val left = sorted.drop(quotaPerPokemon)

            equalizedCandidates.addAll(taken)
            leftoverMemories.addAll(left)
        }

        if (equalizedCandidates.size < maxTotalCandidates && leftoverMemories.isNotEmpty()) {
            val remainingSlots = maxTotalCandidates - equalizedCandidates.size
            val sortedLeftovers = leftoverMemories.sortedWith(compareByDescending<Pair<Memory, Int>> { it.second }.thenByDescending { it.first.createdTick })
            equalizedCandidates.addAll(sortedLeftovers.take(remainingSlots))
        }

        val scoredMemories = equalizedCandidates.sortedWith(compareByDescending<Pair<Memory, Int>> { it.second }.thenByDescending { it.first.createdTick })

        val stopWords = setOf(
            "para", "com", "que", "como", "mais", "sobre", "quando", "depois", "eles", "elas", "essa", "esse",
            "esta", "este", "muito", "mesmo", "ainda", "assim", "agora", "aqui", "onde", "quem", "qual",
            "with", "from", "that", "this", "they", "them", "then", "there", "where", "when", "about", "more"
        )

        val participantNames = participatingPokemon.map { (it.nickname?.string?.takeIf { s -> s.isNotBlank() } ?: it.species.name).lowercase() }.toSet() +
            setOf(player.name.string.lowercase())

        fun extractMeaningfulWords(text: String): Set<String> {
            return text.lowercase()
                .split(Regex("\\W+"))
                .filter { it.length > 2 && it !in stopWords && it !in participantNames }
                .toSet()
        }

        val selectedMemories = mutableListOf<Memory>()
        val selectedKeywords = mutableSetOf<String>()
        val selectedTexts = mutableListOf<String>()

        for ((m, _) in scoredMemories.filter { it.second >= 2 }) {
            val words2 = extractMeaningfulWords(m.memory)
            val isTooSimilarText = selectedTexts.any { existingText ->
                val words1 = extractMeaningfulWords(existingText)
                val intersection = words1.intersect(words2).size
                val union = words1.union(words2).size
                val jaccard = if (union > 0) intersection.toDouble() / union else 0.0
                jaccard > 0.38
            }

            val overlapCount = m.keywords.count { it in selectedKeywords }
            val isTooSimilarKeywords = m.keywords.isNotEmpty() && (overlapCount.toDouble() / m.keywords.size > 0.7)

            if (!isTooSimilarText && !isTooSimilarKeywords) {
                if (selectedMemories.size < config.maxRelevantMemories) {
                    selectedMemories.add(m)
                    selectedKeywords.addAll(m.keywords)
                    selectedTexts.add(m.memory)
                }
            }
        }

        fun resolveParticipantName(uuidStr: String): String {
            val uuid = try { UUID.fromString(uuidStr) } catch (_: Exception) { null } ?: return uuidStr.take(5)
            val alias = reversePokemonAliasMap[player.uuid]?.get(uuid)
            if (alias != null) return alias

            val partyPoke = PokemonQuery.getAllPokemon(player).find { it.uuid == uuid }
            if (partyPoke != null) {
                return partyPoke.nickname?.string?.takeIf { it.isNotBlank() } ?: partyPoke.species.name
            }

            val level = player.serverLevel()
            val entity = level.getEntity(uuid)
            if (entity is PokemonEntity) {
                val poke = entity.pokemon
                return poke.nickname?.string?.takeIf { it.isNotBlank() } ?: poke.species.name
            }

            return "Pokémon (${uuidStr.take(5)})"
        }

        return buildString {
            if (selectedFavoriteMemories.isNotEmpty()) {
                appendLine("[FAVORITE MEMORIES]")
                selectedFavoriteMemories.forEach { m ->
                    val partsStr = m.participants.joinToString(", ") { resolveParticipantName(it) }
                    appendLine("- Memory: ${m.memory} (Participants: $partsStr) | Keywords: ${m.keywords.joinToString(", ")}")
                }
                appendLine()
            }

            when {
                forcedRelevantMemory != null -> {
                    appendLine("[RELEVANT MEMORIES]")
                    if (forcedRelevantMemory == "NO_MEMORY") {
                        appendLine("NO_MEMORY")
                    } else {
                        val formattedMem = if (forcedRelevantMemory.trimStart().startsWith("-")) forcedRelevantMemory.trim() else "- Memory: ${forcedRelevantMemory.trim()}"
                        appendLine(formattedMem)
                    }
                    appendLine()
                }
                config.enableAiMemoryRetrieval && scoredMemories.isNotEmpty() -> {
                    val aiCandidates = scoredMemories.take(maxTotalCandidates)
                    appendLine("[CANDIDATE_MEMORIES]")
                    appendLine("PLAYER_MESSAGE:${moreText.trim()}")
                    aiCandidates.forEachIndexed { idx, (m, _) ->
                        appendLine("${idx + 1}. ${m.memory}")
                    }
                    appendLine("[/CANDIDATE_MEMORIES]")
                    appendLine()
                }
                selectedMemories.isNotEmpty() -> {
                    appendLine("[RELEVANT MEMORIES]")
                    selectedMemories.forEach { m ->
                        val partsStr = m.participants.joinToString(", ") { resolveParticipantName(it) }
                        appendLine("- Memory: ${m.memory} (Participants: $partsStr) | Keywords: ${m.keywords.joinToString(", ")}")
                    }
                    appendLine()
                }
            }
        }
    }

    private fun findLookedAtPokemonName(
        player: ServerPlayer,
        activePokemon: List<Pokemon>,
        nearbyPokemonEntities: List<PokemonEntity>,
        reverseAliases: Map<UUID, String>
    ): String? {
        val maxDistance = PlayerNicknameManager.getInteractionRadius(player.uuid)
        val eyePos = player.eyePosition
        val lookVec = player.lookAngle
        val rayEnd = eyePos.add(lookVec.scale(maxDistance))

        val candidates = buildList {
            activePokemon.forEach { p ->
                val e = p.entity
                if (e != null && e.isAlive && !e.isRemoved && e.level() == player.level()) {
                    val name = reverseAliases[p.uuid]
                        ?: reverseAliases[e.uuid]
                        ?: p.nickname?.string?.takeIf { it.isNotBlank() }
                        ?: p.species.name
                    add(e to name)
                }
            }
            nearbyPokemonEntities.forEach { e ->
                if (e.isAlive && !e.isRemoved && e.level() == player.level()) {
                    val name = reverseAliases[e.uuid]
                        ?: reverseAliases[e.pokemon.uuid]
                        ?: e.pokemon.nickname?.string?.takeIf { it.isNotBlank() }
                        ?: e.pokemon.species.name
                    add(e to name)
                }
            }
        }
        if (candidates.isEmpty()) return null

        var directHitUuid: UUID? = null
        var directHitName: String? = null
        var directHitDistSqr = Double.MAX_VALUE
        val coneMatches = mutableListOf<Triple<UUID, String, Double>>()
        val coneThreshold = 0.94 // ~20 degree cone

        for ((entity, displayName) in candidates) {
            val center = entity.boundingBox.center
            if (eyePos.distanceToSqr(center) > maxDistance * maxDistance) continue
            if (!player.hasLineOfSight(entity)) continue

            val hit = entity.boundingBox.inflate(0.35).clip(eyePos, rayEnd)
            if (hit.isPresent) {
                val hitDistSqr = eyePos.distanceToSqr(hit.get())
                if (hitDistSqr < directHitDistSqr) {
                    directHitDistSqr = hitDistSqr
                    directHitUuid = entity.uuid
                    directHitName = displayName
                }
            }

            val toEntity = center.subtract(eyePos)
            if (toEntity.lengthSqr() > 1e-6) {
                val dot = lookVec.dot(toEntity.normalize())
                if (dot > coneThreshold) {
                    coneMatches.add(Triple(entity.uuid, displayName, dot))
                }
            }
        }

        val result = mutableListOf<String>()
        if (directHitName != null) {
            result += "$directHitName (directly)"
        }
        coneMatches
            .filter { it.first != directHitUuid }
            .sortedByDescending { it.third }
            .distinctBy { it.second }
            .take(3 - result.size)
            .forEach { result += it.second }

        return result.takeIf { it.isNotEmpty() }?.joinToString(", ")
    }

    private fun selectPasturePokemonForPrompt(
        player: ServerPlayer,
        pastureEntities: List<PokemonEntity>,
        playerMessage: String,
        limit: Int = MAX_PASTURE_POKEMON_IN_PROMPT
    ): List<PokemonEntity> {
        val awake = pastureEntities.filter {
            it.isAlive && !it.isRemoved && it.pokemon.currentHealth > 0 &&
                !it.isSleeping && !PokemonQuery.isPokemonSleeping(it.pokemon)
        }.distinctBy { it.pokemon.uuid }
        if (awake.size <= limit) return awake

        val selected = mutableListOf<PokemonEntity>()
        val selectedUuids = mutableSetOf<UUID>()
        fun tryAdd(e: PokemonEntity): Boolean {
            if (selected.size >= limit) return false
            if (selectedUuids.add(e.pokemon.uuid)) {
                selected.add(e)
                return true
            }
            return false
        }

        // Tier 1: Mentioned by nickname, species, or 4-char UUID prefix in player message
        val msgLower = playerMessage.lowercase()
        if (msgLower.isNotBlank()) {
            val tokens = msgLower.split(Regex("[^a-z0-9áéíóúâêîôûãõç]+")).filter { it.length >= 2 }.toSet()
            awake.filter { e ->
                val p = e.pokemon
                val nick = p.nickname?.string?.trim()?.lowercase()
                val spName = p.species.name.lowercase()
                val spPath = p.species.resourceIdentifier.path.lowercase()
                val pU4 = p.uuid.toString().substring(0, 4).lowercase()
                val eU4 = e.uuid.toString().substring(0, 4).lowercase()
                (nick != null && nick.isNotEmpty() && (nick in tokens || msgLower.contains(nick))) ||
                    spName in tokens || spPath in tokens || pU4 in tokens || eU4 in tokens
            }.forEach { tryAdd(it) }
        }
        if (selected.size >= limit) return selected

        // Tier 2: Player looking directly at or within ~20° cone
        val maxDistance = PlayerNicknameManager.getInteractionRadius(player.uuid)
        val eyePos = player.eyePosition
        val lookVec = player.lookAngle
        val rayEnd = eyePos.add(lookVec.scale(maxDistance))
        val directHits = mutableListOf<Pair<PokemonEntity, Double>>()
        val coneHits = mutableListOf<Pair<PokemonEntity, Double>>()
        for (e in awake) {
            if (e.pokemon.uuid in selectedUuids) continue
            val center = e.boundingBox.center
            if (eyePos.distanceToSqr(center) > maxDistance * maxDistance) continue
            if (!player.hasLineOfSight(e)) continue
            val hit = e.boundingBox.inflate(0.35).clip(eyePos, rayEnd)
            if (hit.isPresent) {
                directHits.add(e to eyePos.distanceToSqr(hit.get()))
            } else {
                val toEntity = center.subtract(eyePos)
                if (toEntity.lengthSqr() > 1e-6) {
                    val dot = lookVec.dot(toEntity.normalize())
                    if (dot > 0.94) coneHits.add(e to dot)
                }
            }
        }
        directHits.sortedBy { it.second }.forEach { tryAdd(it.first) }
        coneHits.sortedByDescending { it.second }.forEach { tryAdd(it.first) }
        if (selected.size >= limit) return selected

        // Tier 3: Recent conversation continuity
        val nowTick = player.server.tickCount.toLong()
        val recentMap = recentPastureParticipants[player.uuid]
        if (recentMap != null && recentMap.isNotEmpty()) {
            recentMap.entries.removeIf { it.value <= nowTick }
            awake.filter { it.pokemon.uuid !in selectedUuids && recentMap.containsKey(it.pokemon.uuid) }
                .sortedByDescending { recentMap[it.pokemon.uuid] ?: 0L }
                .forEach { tryAdd(it) }
        }
        if (selected.size >= limit) return selected

        // Tier 4: Species diversity round-robin ordered by distance (prevents one herd from crowding out others)
        val remaining = awake.filter { it.pokemon.uuid !in selectedUuids }
        val bySpecies = remaining.groupBy { it.pokemon.species.resourceIdentifier.path }
            .values
            .map { group -> group.sortedBy { it.distanceTo(player) } }
        var round = 0
        while (selected.size < limit) {
            val roundCandidates = bySpecies.mapNotNull { it.getOrNull(round) }
                .sortedBy { it.distanceTo(player) }
            if (roundCandidates.isEmpty()) break
            for (e in roundCandidates) {
                tryAdd(e)
                if (selected.size >= limit) break
            }
            round++
        }
        return selected
    }

    private fun registerPastureAliases(
        player: ServerPlayer,
        activePokemon: List<Pokemon>,
        selectedPastureEntities: List<PokemonEntity>
    ) {
        if (selectedPastureEntities.isEmpty()) return
        val aliasMap = pokemonAliasMap.getOrPut(player.uuid) { mutableMapOf() }
        val reverseMap = reversePokemonAliasMap.getOrPut(player.uuid) { mutableMapOf() }

        val activeBaseNames = activePokemon.map { p ->
            (p.nickname?.string?.takeIf { it.isNotBlank() } ?: p.species.resourceIdentifier.path)
                .replaceFirstChar { it.uppercase() }
                .lowercase()
        }.toSet()

        val pastureNameCounts = selectedPastureEntities.groupingBy { e ->
            (e.pokemon.nickname?.string?.takeIf { it.isNotBlank() } ?: e.pokemon.species.resourceIdentifier.path)
                .replaceFirstChar { it.uppercase() }
                .lowercase()
        }.eachCount()

        selectedPastureEntities.forEach { entity ->
            val poke = entity.pokemon
            val rawName = poke.nickname?.string?.takeIf { it.isNotBlank() } ?: poke.species.resourceIdentifier.path
            val baseName = rawName.replaceFirstChar { it.uppercase() }
            val pUuid4 = poke.uuid.toString().substring(0, 4)
            val eUuid4 = entity.uuid.toString().substring(0, 4)
            val isDuplicate = baseName.lowercase() in activeBaseNames || (pastureNameCounts[baseName.lowercase()] ?: 0) > 1

            val promptName = if (isDuplicate) "${baseName}_$pUuid4" else baseName
            aliasMap["${baseName}_$pUuid4"] = poke.uuid
            aliasMap["${baseName}_$eUuid4"] = poke.uuid
            if (!isDuplicate) {
                aliasMap.putIfAbsent(baseName, poke.uuid)
            }
            reverseMap[poke.uuid] = promptName
            reverseMap[entity.uuid] = promptName
        }
    }

    private fun appendPasturePokemonPromptSection(
        sb: StringBuilder,
        player: ServerPlayer,
        selectedPastureEntities: List<PokemonEntity>
    ): Boolean {
        if (selectedPastureEntities.isEmpty()) return false
        val reverseAliases = reversePokemonAliasMap[player.uuid] ?: emptyMap()
        val clientConf = try { vito.cobblebrain.config.ClientConfigHandler.clientConfig } catch (_: Throwable) { null }
        var hasTalkRestriction = false

        sb.appendLine("[PASTURE POKEMON]")
        sb.appendLine("(Owned Pokémon staying in your nearby Pasture Block — they can talk and bond with you, but CANNOT execute # actions or leave the pasture.)")
        selectedPastureEntities.forEach { entity ->
            val p = entity.pokemon
            val rawBaseName = p.nickname?.string?.takeIf { it.isNotBlank() } ?: p.species.name
            val displayName = reverseAliases[p.uuid] ?: rawBaseName

            val parts = mutableListOf<String>()
            parts += "Name: $displayName"
            if (p.nickname != null) {
                parts += "Species: ${p.species.name}"
            }
            parts += p.types.joinToString("/") { it.name }
            parts += p.gender.toString()
            formatPokemonStatus(p)?.let { parts += "Status: $it" }
            parts += "Lvl${p.level}"
            if (clientConf?.showHunger == true) {
                val fullnessPercent = ((p.currentFullness.toFloat() / p.getMaxFullness().toFloat()) * 100f).toInt()
                val hungerState = when {
                    fullnessPercent < 10 -> "very hungry"
                    fullnessPercent <= 30 -> "hungry"
                    fullnessPercent <= 50 -> "normal"
                    fullnessPercent <= 80 -> "satisfied"
                    else -> "completely full"
                }
                parts += "$hungerState ($fullnessPercent%)"
            }
            parts += "Nature: ${p.effectiveNature.name.path}"
            val friendshipPercent = ((p.friendship.toFloat() / config.maxFriendship.toFloat()) * 100).toInt()
            parts += "Friendship: $friendshipPercent%"
            parts += "In Pasture"
            sb.appendLine(parts.joinToString(" | "))

            val personality = MemorySystem.loadPersonality(p.uuid.toString(), rawBaseName)
            val personalityParts = mutableListOf<String>()
            if (personality.about.isNotBlank()) personalityParts += "About: ${personality.about}"
            if (personality.traits.isNotEmpty()) personalityParts += "Traits: ${personality.traits.joinToString(", ")}"
            if (personality.quirks.isNotEmpty()) personalityParts += "Quirks: ${personality.quirks.joinToString(", ")}"
            if (personality.likes.isNotEmpty()) personalityParts += "Likes: ${personality.likes.joinToString(", ")}"
            if (personality.dislikes.isNotEmpty()) personalityParts += "Dislikes: ${personality.dislikes.joinToString(", ")}"
            if (personalityParts.isNotEmpty()) {
                sb.appendLine(personalityParts.joinToString(" | "))
            }

            val restrictions = mutableListOf("Cannot execute actions (In Pasture — dialogue only)")
            if (!personality.effectiveCanTalk) {
                hasTalkRestriction = true
                restrictions += "Cannot talk (Must remain silent; do NOT generate speech or spoken dialogue for this Pokémon)"
            }
            if (!personality.effectiveCanUpdatePersonality) {
                restrictions += "Cannot alter personality (Personality/traits/quirks are locked)"
            }
            sb.appendLine("Restrictions: ${restrictions.joinToString(" | ")}")
        }
        sb.appendLine()
        return hasTalkRestriction
    }

    private fun selectSharedOtherTrainerPokemon(
        speaker: ServerPlayer,
        otherEntities: List<PokemonEntity>,
        playerMessage: String,
        maxPokemon: Int = 6,
        maxTrainers: Int = 3
    ): List<PokemonEntity> {
        if (!isSharedMultiplayerDialogueActive(speaker) || otherEntities.isEmpty()) return emptyList()

        val eligible = otherEntities.filter { entity ->
            if (isPasturedPokemonEntity(entity)) return@filter false
            val p = entity.pokemon
            if (!entity.isAlive || entity.isRemoved || p.currentHealth <= 0 ||
                entity.isSleeping || PokemonQuery.isPokemonSleeping(p)
            ) return@filter false

            val ownerUuid = p.getOwnerUUID() ?: return@filter false
            if (ownerUuid == speaker.uuid) return@filter false
            val owner = speaker.server.playerList.getPlayer(ownerUuid) ?: return@filter false
            if (!owner.isAlive || owner.level() != speaker.level()) return@filter false

            val listenDist = PlayerNicknameManager.getChatListenDistance(owner.uuid)
            if (listenDist <= 0 || owner.distanceTo(speaker) > listenDist.toDouble()) return@filter false

            val baseName = p.nickname?.string?.takeIf { it.isNotBlank() } ?: p.species.name
            MemorySystem.loadPersonality(p.uuid.toString(), baseName).effectiveCanTalk
        }.distinctBy { it.pokemon.uuid }

        if (eligible.isEmpty()) return emptyList()

        val selected = mutableListOf<PokemonEntity>()
        val selectedUuids = mutableSetOf<UUID>()
        val selectedTrainers = mutableSetOf<UUID>()

        fun tryAdd(e: PokemonEntity): Boolean {
            if (selected.size >= maxPokemon) return false
            val ownerUuid = e.pokemon.getOwnerUUID() ?: return false
            if (ownerUuid !in selectedTrainers && selectedTrainers.size >= maxTrainers) return false
            if (selectedUuids.add(e.pokemon.uuid)) {
                selectedTrainers.add(ownerUuid)
                selected.add(e)
                return true
            }
            return false
        }

        // Tier 1: Mentioned by Pokémon name/species or trainer name/nickname
        val msgLower = playerMessage.lowercase()
        if (msgLower.isNotBlank()) {
            val tokens = msgLower.split(Regex("[^a-z0-9áéíóúâêîôûãõç]+")).filter { it.length >= 2 }.toSet()
            eligible.filter { e ->
                val p = e.pokemon
                val nick = p.nickname?.string?.trim()?.lowercase()
                val spName = p.species.name.lowercase()
                val spPath = p.species.resourceIdentifier.path.lowercase()
                val owner = p.getOwnerUUID()?.let { speaker.server.playerList.getPlayer(it) }
                val ownerIgn = owner?.name?.string?.lowercase()
                val ownerPref = owner?.let { PlayerNicknameManager.get(it.uuid, it.name.string).lowercase() }
                (nick != null && nick.isNotEmpty() && (nick in tokens || msgLower.contains(nick))) ||
                    spName in tokens || spPath in tokens ||
                    (ownerIgn != null && ownerIgn in tokens) ||
                    (ownerPref != null && ownerPref in tokens)
            }.sortedBy { it.distanceTo(speaker) }.forEach { tryAdd(it) }
        }
        if (selected.size >= maxPokemon) return selected

        // Tier 2: Speaker looking directly at or within ~20° cone
        val maxDistance = PlayerNicknameManager.getInteractionRadius(speaker.uuid)
        val eyePos = speaker.eyePosition
        val lookVec = speaker.lookAngle
        val rayEnd = eyePos.add(lookVec.scale(maxDistance))
        val directHits = mutableListOf<Pair<PokemonEntity, Double>>()
        val coneHits = mutableListOf<Pair<PokemonEntity, Double>>()
        for (e in eligible) {
            if (e.pokemon.uuid in selectedUuids) continue
            val center = e.boundingBox.center
            if (eyePos.distanceToSqr(center) > maxDistance * maxDistance) continue
            if (!speaker.hasLineOfSight(e)) continue
            val hit = e.boundingBox.inflate(0.35).clip(eyePos, rayEnd)
            if (hit.isPresent) {
                directHits.add(e to eyePos.distanceToSqr(hit.get()))
            } else {
                val toEntity = center.subtract(eyePos)
                if (toEntity.lengthSqr() > 1e-6) {
                    val dot = lookVec.dot(toEntity.normalize())
                    if (dot > 0.94) coneHits.add(e to dot)
                }
            }
        }
        directHits.sortedBy { it.second }.forEach { tryAdd(it.first) }
        coneHits.sortedByDescending { it.second }.forEach { tryAdd(it.first) }
        if (selected.size >= maxPokemon) return selected

        // Tier 3: Round-robin across trainers ordered by distance (fair representation with 2-3+ trainers)
        val remaining = eligible.filter { it.pokemon.uuid !in selectedUuids }
        val byTrainer = remaining.groupBy { it.pokemon.getOwnerUUID() }
            .values
            .map { group -> group.sortedBy { it.distanceTo(speaker) } }
        var round = 0
        while (selected.size < maxPokemon) {
            val roundCandidates = byTrainer.mapNotNull { it.getOrNull(round) }
                .sortedBy { it.distanceTo(speaker) }
            if (roundCandidates.isEmpty()) break
            for (e in roundCandidates) {
                tryAdd(e)
                if (selected.size >= maxPokemon) break
            }
            round++
        }
        return selected
    }

    private fun registerSharedOtherTrainerAliases(
        speaker: ServerPlayer,
        activePokemon: List<Pokemon>,
        selectedPastureEntities: List<PokemonEntity>,
        sharedOtherEntities: List<PokemonEntity>
    ): Map<UUID, String> {
        if (sharedOtherEntities.isEmpty()) return emptyMap()
        val aliasMap = pokemonAliasMap.getOrPut(speaker.uuid) { mutableMapOf() }
        val reverseMap = reversePokemonAliasMap.getOrPut(speaker.uuid) { mutableMapOf() }
        val assigned = mutableMapOf<UUID, String>()

        val takenBaseNames = (activePokemon.map { p ->
            (p.nickname?.string?.takeIf { it.isNotBlank() } ?: p.species.resourceIdentifier.path)
                .replaceFirstChar { it.uppercase() }.lowercase()
        } + selectedPastureEntities.map { e ->
            (e.pokemon.nickname?.string?.takeIf { it.isNotBlank() } ?: e.pokemon.species.resourceIdentifier.path)
                .replaceFirstChar { it.uppercase() }.lowercase()
        }).toSet()

        val sharedNameCounts = sharedOtherEntities.groupingBy { e ->
            (e.pokemon.nickname?.string?.takeIf { it.isNotBlank() } ?: e.pokemon.species.resourceIdentifier.path)
                .replaceFirstChar { it.uppercase() }.lowercase()
        }.eachCount()

        sharedOtherEntities.forEach { entity ->
            val poke = entity.pokemon
            val rawName = poke.nickname?.string?.takeIf { it.isNotBlank() } ?: poke.species.resourceIdentifier.path
            val baseName = rawName.replaceFirstChar { it.uppercase() }
            val pUuid4 = poke.uuid.toString().substring(0, 4)
            val eUuid4 = entity.uuid.toString().substring(0, 4)
            val isDuplicate = baseName.lowercase() in takenBaseNames || (sharedNameCounts[baseName.lowercase()] ?: 0) > 1

            val promptName = if (isDuplicate) "${baseName}_$pUuid4" else baseName
            aliasMap["${baseName}_$pUuid4"] = poke.uuid
            aliasMap["${baseName}_$eUuid4"] = poke.uuid
            if (!isDuplicate) {
                aliasMap.putIfAbsent(baseName, poke.uuid)
            }
            reverseMap[poke.uuid] = promptName
            reverseMap[entity.uuid] = promptName
            assigned[poke.uuid] = promptName
        }
        return assigned
    }

    private fun appendSharedOtherTrainerPokemonSection(
        sb: StringBuilder,
        speaker: ServerPlayer,
        sharedOtherEntities: List<PokemonEntity>
    ) {
        if (sharedOtherEntities.isEmpty()) return
        val reverseAliases = reversePokemonAliasMap[speaker.uuid] ?: emptyMap()
        val speakerPreferred = PlayerNicknameManager.get(speaker.uuid, speaker.name.string)
        val speakerLabel = if (speakerPreferred.equals(speaker.name.string, ignoreCase = true)) {
            speakerPreferred
        } else {
            "$speakerPreferred (${speaker.name.string})"
        }

        sb.appendLine("[OTHER TRAINERS' ACTIVE POKEMON]")
        sb.appendLine("(Shared multiplayer dialogue: these active Pokémon belong to other nearby trainers. They CAN speak and interact in dialogue alongside your team, but CANNOT execute # actions. Note: [ABOUT THE PLAYER] describes ONLY $speakerLabel, NOT these other trainers.)")
        sharedOtherEntities.forEach { entity ->
            val p = entity.pokemon
            val rawBaseName = p.nickname?.string?.takeIf { it.isNotBlank() } ?: p.species.name
            val displayName = reverseAliases[p.uuid] ?: rawBaseName
            val ownerPlayer = p.getOwnerUUID()?.let { speaker.server.playerList.getPlayer(it) }
            val ownerName = ownerPlayer?.let {
                val preferred = PlayerNicknameManager.get(it.uuid, it.name.string)
                val username = it.name.string
                if (preferred.equals(username, ignoreCase = true)) preferred else "$preferred ($username)"
            } ?: "another trainer"

            val parts = mutableListOf<String>()
            parts += "Name: $displayName"
            if (p.nickname != null) {
                parts += "Species: ${p.species.name}"
            }
            parts += "Owner: $ownerName"
            parts += p.types.joinToString("/") { it.name }
            parts += p.gender.toString()
            formatPokemonStatus(p)?.let { parts += "Status: $it" }
            parts += "Lvl${p.level}"
            parts += "Nature: ${p.effectiveNature.name.path}"
            val friendshipPercent = ((p.friendship.toFloat() / config.maxFriendship.toFloat()) * 100).toInt()
            parts += "Friendship with $ownerName: $friendshipPercent%"
            sb.appendLine(parts.joinToString(" | "))

            val personality = MemorySystem.loadPersonality(p.uuid.toString(), rawBaseName)
            val personalityParts = mutableListOf<String>()
            if (personality.about.isNotBlank()) {
                val safeAbout = personality.about.replace(Regex("\\s+"), " ").trim().take(240)
                personalityParts += "About: $safeAbout"
            }
            if (personality.traits.isNotEmpty()) personalityParts += "Traits: ${personality.traits.joinToString(", ")}"
            if (personality.quirks.isNotEmpty()) personalityParts += "Quirks: ${personality.quirks.joinToString(", ")}"
            if (personality.likes.isNotEmpty()) personalityParts += "Likes: ${personality.likes.joinToString(", ")}"
            if (personality.dislikes.isNotEmpty()) personalityParts += "Dislikes: ${personality.dislikes.joinToString(", ")}"
            if (personalityParts.isNotEmpty()) {
                sb.appendLine(personalityParts.joinToString(" | "))
            }
            sb.appendLine("Restrictions: Cannot execute actions (belongs to $ownerName)")
        }
        sb.appendLine()
    }

    fun buildForegroundPrompt(
        player: ServerPlayer,
        pokemons: List<Pokemon>,
        moreText: String,
        forcedRelevantMemory: String? = null,
        recommendedTopics: List<String>? = null
    ): String {
        lastPlayerMessage[player.uuid] = if (recommendedTopics != null) "[SPONTANEOUS DIALOGUE]" else moreText.substringBefore("[QUEST EVENT]").trim()
        val shoulderPokemon = PokemonQuery.getAllPokemon(player)
            .filter {
                it.currentHealth > 0 && !PokemonQuery.isPokemonSleeping(it) && PokemonQuery.isShoulderMounted(player, it)
            }
        val activePokemon = (pokemons.filter {
            !PokemonQuery.isPokemonSleeping(it)
        } + shoulderPokemon).distinctBy { it.uuid }
        val activeUuids = activePokemon.map { it.uuid }.toSet()

        generatePokemonAliases(player, activePokemon)
        val context = collectWorldContext(player)

        // RESET MAPS
        pokemonAliasMap[player.uuid] = mutableMapOf()
        reversePokemonAliasMap[player.uuid] = mutableMapOf()

        val allPokemon = activePokemon
        val nameCounters = mutableMapOf<String, Int>()

        allPokemon.forEach { pokemon ->
            val rawName = pokemon.nickname?.string?.takeIf { it.isNotBlank() } ?: pokemon.species.resourceIdentifier.path
            val baseName = rawName.replaceFirstChar { it.uppercase() }
            val current = nameCounters.getOrDefault(baseName, 0) + 1
            nameCounters[baseName] = current

            val sameNameCount = activePokemon.count {
                val otherRaw = it.nickname?.string?.takeIf { n -> n.isNotBlank() } ?: it.species.resourceIdentifier.path
                otherRaw.replaceFirstChar { c -> c.uppercase() } == baseName
            }

            val displayName = if (sameNameCount <= 1) baseName else "$baseName#$current"
            pokemonAliasMap[player.uuid]?.put(displayName, pokemon.uuid)
            if (displayName.contains("#")) {
                pokemonAliasMap[player.uuid]?.putIfAbsent(baseName, pokemon.uuid)
            }
            reversePokemonAliasMap[player.uuid]?.put(pokemon.uuid, displayName)
            pokemon.entity?.uuid?.let { reversePokemonAliasMap[player.uuid]?.put(it, displayName) }
        }

        context.nearbyPokemonEntities.forEach { entity ->
            val poke = entity.pokemon
            val rawName = poke.nickname?.string?.takeIf { it.isNotBlank() } ?: poke.species.resourceIdentifier.path
            val baseName = rawName.replaceFirstChar { it.uppercase() }
            val eUuid4 = entity.uuid.toString().substring(0, 4)
            val pUuid4 = poke.uuid.toString().substring(0, 4)

            val wildNameEntity = "${baseName}_$eUuid4"
            val wildNamePoke = "${baseName}_$pUuid4"
            pokemonAliasMap[player.uuid]?.put(wildNameEntity, poke.uuid)
            pokemonAliasMap[player.uuid]?.put(wildNamePoke, poke.uuid)
            if (pokemonAliasMap[player.uuid]?.containsKey(baseName) != true) {
                pokemonAliasMap[player.uuid]?.put(baseName, poke.uuid)
            }
            reversePokemonAliasMap[player.uuid]?.put(poke.uuid, wildNameEntity)
            reversePokemonAliasMap[player.uuid]?.put(entity.uuid, wildNameEntity)
        }

        val selectedPastureEntities = selectPasturePokemonForPrompt(player, context.nearbyPastureEntities, moreText)
        val selectedPasturePokemon = selectedPastureEntities.map { it.pokemon }
        registerPastureAliases(player, activePokemon, selectedPastureEntities)

        val sharedOtherEntities = if (isSharedMultiplayerDialogueActive(player)) {
            selectSharedOtherTrainerPokemon(player, context.nearbyOtherPlayerPokemonEntities, moreText)
        } else {
            emptyList()
        }
        val sharedOtherAliases = registerSharedOtherTrainerAliases(player, activePokemon, selectedPastureEntities, sharedOtherEntities)
        if (sharedOtherEntities.isNotEmpty()) {
            val byOwner = sharedOtherEntities
                .groupBy { it.pokemon.getOwnerUUID() }
                .filterKeys { it != null }
                .mapKeys { it.key!! }
                .mapValues { entry -> entry.value.map { it.pokemon } }
            activeSharedDialogues[player.uuid] = SharedDialogueContext(
                speakerUuid = player.uuid,
                listenerUuids = byOwner.keys,
                includedPokemonByOwner = byOwner,
                aliasesByPokemonUuid = sharedOtherAliases,
                createdTick = player.server.tickCount.toLong()
            )
        } else {
            activeSharedDialogues.remove(player.uuid)
        }

        val playerIdRadius = maxOf(
            32.0,
            PlayerNicknameManager.getChatListenDistance(player.uuid).toDouble(),
            PlayerNicknameManager.getInteractionRadius(player.uuid)
        )
        val nearbyPlayers = player.server.playerList.players.filter {
            it == player || (it.level() == player.level() && it.distanceTo(player) <= playerIdRadius)
        }

        fun compactId(id: String?): String {
            if (id == null) return "unknown"
            return id.substringAfterLast(":").substringAfterLast(".")
        }

        fun String?.takeIfUseful(): String? {
            val cleaned = this?.trim() ?: return null
            return when (cleaned.lowercase()) {
                "", "null", "nenhum", "vazio", "false", "none" -> null
                else -> cleaned
            }
        }

        return buildString {
            // Player Identifiers
            appendLine("[PLAYER IDS]")
            val ownerPreferred = PlayerNicknameManager.get(player.uuid, player.name.string)
            appendLine("$ownerPreferred (${player.name.string}) [OWNER]")
            nearbyPlayers.forEach { other ->
                if (other.uuid != player.uuid) {
                    val otherPreferred = PlayerNicknameManager.get(other.uuid, other.name.string)
                    appendLine("$otherPreferred (${other.name.string})")
                }
            }
            appendLine()

            temporaryFeedback[player.uuid]
                ?.takeIf { it.isNotEmpty() }
                ?.let { feedbacks ->
                    appendLine("[RECENT FEEDBACK]")
                    feedbacks.forEach {
                        appendLine("- ${it.text}")
                    }
                    appendLine()
                }

            // Compute memories first so we know if this is an AI memory retrieval pre-pass (don't consume one-shot events on pre-pass)
            val memorySection = if (recommendedTopics == null) {
                buildMemoryPromptSection(player, activePokemon, context, moreText, forcedRelevantMemory, selectedPasturePokemon)
            } else ""
            val isMemoryRetrievalPass = memorySection.contains("[CANDIDATE_MEMORIES]")

            // Inject last session summary when joining (count == 0) and every 10 prompts
            val sessionSummary = CobblebrainWorldSave.getSessionSummary(player.uuid.toString())
            val includeRecapHere = sessionSummary != null && config.enableRecap &&
                shouldIncludeSessionRecap(player.uuid, incrementCounter = !isMemoryRetrievalPass)
            if (includeRecapHere) {
                appendLine("[LAST SESSION RECAP]")
                appendLine(sessionSummary)
                appendLine()
            }

            // Player Message / Spontaneous Conversation Section
            if (recommendedTopics != null) {
                appendLine("[SPONTANEOUS POKÉMON CONVERSATION]")
                appendLine("The Pokémon are speaking autonomously with each other and/or with their trainer.")
                appendLine()
                appendLine("Topic & Character Guidelines:")
                appendLine("- Look at [LAST INTERACTIONS] and [RECOMMENDED TOPICS].")
                appendLine("- Choose a topic directly from [RECOMMENDED TOPICS] (continue [LAST INTERACTIONS] only if the Pokémon involved are still present in [ACTIVE POKEMON] or [NEARBY POKEMON], otherwise pick a new topic from [RECOMMENDED TOPICS]) that best fits each Pokémon's nature, traits, and the significance of recent events:")
                appendLine("  * If a high-impact event occurred recently (e.g. took heavy damage, fainted a strong foe, found treasure, nearby danger), prioritize reacting to that event from [RECOMMENDED TOPICS]!")
                appendLine("  * If recent events are minor or uneventful, choose the topic from [RECOMMENDED TOPICS] that best aligns with their nature and traits.")
                appendLine("- If commenting on a topic, keep it direct, casual, and in-character.")
                appendLine("- Keep the dialogue lively, casual, and creature-like.")
                appendLine()
                appendLine("[RECOMMENDED TOPICS]")
                recommendedTopics.forEach { appendLine("- $it") }
                appendLine()
            } else {
                appendLine("[PLAYER_MESSAGE]")
                appendLine(moreText.trim())
                appendLine()

                // Recent Events (skip consuming on AI memory retrieval pre-pass so they aren't lost on rebuild)
                if (!isMemoryRetrievalPass) {
                    val recentEvents = RecentEventsSystem.getAndClearEvents(activeUuids.toList())
                    if (recentEvents.isNotEmpty()) {
                        appendLine("[RECENT EVENTS]")
                        recentEvents.forEach { appendLine("- $it") }
                        appendLine()
                    }

                    // Injeta nota pendente (ex: abandono de quest) se houver
                    if (config.outputQuests) {
                        val questNote = pendingQuestNote.remove(player.uuid)
                        if (questNote != null) {
                            appendLine("[IMPORTANT NOTE]")
                            appendLine(questNote)
                            appendLine()
                        }
                    }
                }

                // Favorite, Candidate & Relevant Memories (only in normal player conversation)
                if (memorySection.isNotEmpty()) {
                    append(memorySection)
                }
            }

            val activeQuests = CobblebrainWorldSave.getActiveQuests(player)
            val displayedActiveQuests = if (moreText.contains("[QUEST EVENT]")) {
                activeQuests.filterNot { q ->
                    val qType = q.get("type")?.asString ?: ""
                    val qGiver = CobblebrainWorldSave.getGiverNameFromQuest(q)
                    moreText.contains("$qGiver has just started a $qType quest") ||
                        moreText.contains("$qGiver has just started an $qType quest")
                }
            } else {
                activeQuests
            }
            if (displayedActiveQuests.isNotEmpty() && config.outputQuests) {
                appendLine("[ACTIVE QUESTS]")
                appendLine("(Context only — mention active quests naturally when relevant or fitting a Pokémon's personality, without repeating them on every turn.)")
                displayedActiveQuests.forEach { q ->
                    val type = q.get("type").asString
                    val summary = q.get("questSummary")?.asString ?: "No summary"
                    val storyId = q.get("storyId")?.asString ?: "generic"
                    val slot = if (storyId != "generic") "STORY" else "SECONDARY"

                    val goalInfo = when (type) {
                        "BATTLE" -> "Goal: Defeat ${q.get("targetSpecies").asString}"
                        "ITEM" -> "Goal: Collect ${q.get("amount").asInt}x ${q.get("target").asString}"
                        "ADVICE" -> {
                            val points = q.get("points")?.asInt ?: 0
                            val issue = q.get("issue")?.asString ?: "their problem"
                            "Goal: Help with advice about '$issue' | Progress: $points/5"
                        }
                        "LOCATION", "TREASURE" -> {
                            val tx = q.get("targetX").asInt
                            val ty = q.get("targetY").asInt
                            val tz = q.get("targetZ").asInt
                            "Goal: Go to ($tx, $ty, $tz)"
                        }
                        else -> ""
                    }
                    appendLine("- Type: $type | Slot: $slot | $goalInfo | Summary: $summary")
                }
                appendLine()
            }

            // Active Pokemon Summary
            var hasTalkOrActionRestriction = false
            appendLine("[ACTIVE POKEMON]")
            if (activePokemon.isEmpty()) {
                if (selectedPastureEntities.isNotEmpty() || sharedOtherEntities.isNotEmpty() || context.nearbyPokemonEntities.isNotEmpty()) {
                    appendLine("No party Pokémon are currently active, but other Pokémon listed below can still respond.")
                } else {
                    appendLine("No party Pokémon are currently active, so none will participate in the dialogue.")
                }
            } else {
                val nameCounters2 = mutableMapOf<String, Int>()
                activePokemon.forEach { p ->
                    val allMoves = p.moveSet.getMoves().map { it.name }
                    val baseName = p.nickname?.string?.takeIf { it.isNotBlank() } ?: p.species.name
                    val currentCount = nameCounters2.getOrDefault(baseName, 0) + 1
                    nameCounters2[baseName] = currentCount

                    val sameNameCount = allPokemon.count {
                        val otherBase = it.nickname?.string?.takeIf { n -> n.isNotBlank() } ?: it.species.name
                        otherBase == baseName
                    }
                    val displayName = if (sameNameCount <= 1) baseName else "$baseName#$currentCount"

                    val parts = mutableListOf<String>()
                    parts += "Name: $displayName"
                    if (p.nickname != null) {
                        parts += "Species: ${p.species.name}"
                    }
                    parts += p.types.joinToString("/") { it.name }
                    parts += p.gender.toString()
                    if (p.currentHealth < p.maxHealth) {
                        parts += "HP: ${p.currentHealth}/${p.maxHealth}"
                    }
                    formatPokemonStatus(p)?.let { parts += "Status: $it" }
                    parts += "Lvl${p.level}"
                    val clientConf = try { vito.cobblebrain.config.ClientConfigHandler.clientConfig } catch (_: Throwable) { null }
                    if (clientConf?.showHunger == true) {
                        val fullnessPercent = ((p.currentFullness.toFloat() / p.getMaxFullness().toFloat()) * 100f).toInt()
                        val hungerState = when {
                            fullnessPercent < 10 -> "very hungry"
                            fullnessPercent <= 30 -> "hungry"
                            fullnessPercent <= 50 -> "normal"
                            fullnessPercent <= 80 -> "satisfied"
                            else -> "completely full"
                        }
                        parts += "$hungerState ($fullnessPercent%)"
                    }
                    parts += "Nature: ${p.effectiveNature.name.path}"
                    if (allMoves.isNotEmpty()) {
                        parts += "Moves: ${allMoves.joinToString(",")}"
                    }
                    val friendshipPercent = ((p.friendship.toFloat() / config.maxFriendship.toFloat()) * 100).toInt()
                    parts += "Friendship: $friendshipPercent%"
                    val pokeEntity = p.entity
                    val isShoulder = PokemonQuery.isShoulderMounted(player, p)
                    if (pokeEntity != null && pokeEntity.canFly() && (pokeEntity.isPokemonFlying || pokeEntity.isFlying()) && !pokeEntity.onGround()) {
                        parts += "Flying"
                    }
                    if (pokeEntity?.passengers?.any { it is ServerPlayer } == true) parts += "Mounted"
                    if (isShoulder) parts += "Riding player shoulder"
                    if (pokeEntity != null && !isShoulder && pokeEntity.level() == player.level()) {
                        if (pokeEntity.isInWater) parts += "In water"
                        if (pokeEntity.isInLava) parts += "In lava"
                        if (pokeEntity.isOnFire) parts += "On fire"
                        if (context.sensoryData.isRainingOutside &&
                            context.sensoryData.isSheltered &&
                            !context.sensoryData.isDirectlyRainingOnPlayer &&
                            pokeEntity.level().isRainingAt(pokeEntity.blockPosition())
                        ) {
                            parts += "Out in the rain"
                        }
                        val dy = pokeEntity.blockY - player.blockY
                        when {
                            dy <= -10 -> parts += "Far below player"
                            dy >= 10 -> parts += "Far above player"
                            pokeEntity.distanceToSqr(player) >= 400.0 -> parts += "Far from player"
                        }
                    }

                    appendLine(parts.joinToString(" | "))

                    // Karma
                    if (config.enableKarma) {
                        val speciesName = p.species.name
                        val playerUUID = player.stringUUID
                        if (playerUUID != null) {
                            val karmaRoot = CobblebrainWorldSave.data.getAsJsonObject("karma")
                            if (karmaRoot.has(playerUUID)) {
                                val playerKarma = karmaRoot.getAsJsonObject(playerUUID)
                                if (playerKarma.has(speciesName)) {
                                    val karmaValue = playerKarma.get(speciesName).asInt
                                    appendLine("Karma: $karmaValue")
                                }
                            }
                            if (!isMemoryRetrievalPass) {
                                val killRoot = CobblebrainWorldSave.data.getAsJsonObject("kill_count")
                                if (killRoot.has(player.stringUUID)) {
                                    val playerKills = killRoot.getAsJsonObject(player.stringUUID)
                                    playerKills.entrySet().forEach { entry ->
                                        val species = entry.key
                                        val killValue = entry.value.asInt
                                        appendLine("The player killed x$killValue $species")
                                    }
                                    killRoot.add(player.stringUUID, JsonObject())
                                    CobblebrainWorldSave.save()
                                }
                            }
                        }
                    }

                    // Load personality core summary (without background slot generation prompts)
                    val personality = MemorySystem.loadPersonality(p.uuid.toString(), displayName)
                    val personalityParts = mutableListOf<String>()
                    if (personality.about.isNotBlank()) personalityParts += "About: ${personality.about}"
                    if (personality.traits.isNotEmpty()) personalityParts += "Traits: ${personality.traits.joinToString(", ")}"
                    if (personality.quirks.isNotEmpty()) personalityParts += "Quirks: ${personality.quirks.joinToString(", ")}"
                    if (personality.likes.isNotEmpty()) personalityParts += "Likes: ${personality.likes.joinToString(", ")}"
                    if (personality.dislikes.isNotEmpty()) personalityParts += "Dislikes: ${personality.dislikes.joinToString(", ")}"


                    if (personalityParts.isNotEmpty()) {
                        appendLine(personalityParts.joinToString(" | "))
                    }

                    val restrictions = mutableListOf<String>()
                    if (!personality.effectiveCanTalk) {
                        hasTalkOrActionRestriction = true
                        restrictions += "Cannot talk (Must remain silent; do NOT generate speech or spoken dialogue for this Pokémon)"
                    }
                    if (!personality.effectiveCanAct) {
                        hasTalkOrActionRestriction = true
                        restrictions += "Cannot execute actions (Action commands # disabled for this Pokémon)"
                    }
                    if (!personality.effectiveCanUpdatePersonality) {
                        restrictions += "Cannot alter personality (Personality/traits/quirks are locked)"
                    }
                    if (restrictions.isNotEmpty()) {
                        appendLine("Restrictions: ${restrictions.joinToString(" | ")}")
                    }
                }
            }
            appendLine()

            if (appendPasturePokemonPromptSection(this, player, selectedPastureEntities)) {
                hasTalkOrActionRestriction = true
            }

            appendSharedOtherTrainerPokemonSection(this, player, sharedOtherEntities)

            // Nearby Pokemon
            appendLine("[NEARBY POKEMON]")
            if (context.nearbyPokemon.takeIfUseful() != null) {
                appendLine(context.nearbyPokemon)
            } else {
                appendLine("No nearby wild Pokémon are present, so none will participate in the dialogue.")
            }
            appendLine()

            val sharedOtherUuidSet = sharedOtherEntities.map { it.pokemon.uuid }.toSet()
            val nonSharedOtherEntities = context.nearbyOtherPlayerPokemonEntities.filter { it.pokemon.uuid !in sharedOtherUuidSet }
            if (nonSharedOtherEntities.isNotEmpty()) {
                val nonSharedSummary = nonSharedOtherEntities.take(8).joinToString(", ") { entity ->
                    val poke = entity.pokemon
                    val rawName = poke.nickname?.string?.takeIf { it.isNotBlank() } ?: poke.species.resourceIdentifier.path
                    val dName = rawName.replaceFirstChar { it.uppercase() }
                    val ownerUuid = poke.getOwnerUUID() ?: entity.tethering?.playerId
                    val ownerPlayer = ownerUuid?.let { player.server.playerList.getPlayer(it) }
                    val ownerName = when {
                        ownerPlayer != null -> {
                            val preferred = PlayerNicknameManager.get(ownerPlayer.uuid, ownerPlayer.name.string)
                            val username = ownerPlayer.name.string
                            if (preferred.equals(username, ignoreCase = true)) preferred else "$preferred ($username)"
                        }
                        !entity.tethering?.playerName.isNullOrBlank() -> entity.tethering!!.playerName
                        else -> "another trainer"
                    }
                    val locSuffix = if (isPasturedPokemonEntity(entity)) ", in pasture" else ""
                    "$dName (belongs to $ownerName$locSuffix)"
                }
                appendLine("[OTHER TRAINERS' POKEMON]")
                appendLine("(Informational context only — these Pokémon belong to other trainers and are controlled separately. Do NOT generate dialogue, speech, or # actions for them; your Pokémon may only observe or comment on them:)")
                appendLine(nonSharedSummary)
                appendLine()
            }

            // World Context (Skipped in spontaneous dialogue to avoid redundancy with [RECOMMENDED TOPICS])
            if (recommendedTopics == null) {
                appendLine("[WORLD CONTEXT]")
                if (config.outputWorldContext) {
                    val worldParts = mutableListOf<String>()
                    worldParts += compactId(context.biome)
                    context.weather.let { worldParts += it }
                    context.dimension.let { worldParts += it }
                    context.timeLabel.let { worldParts += it }
                    appendLine("World: ${worldParts.joinToString(" | ")}")
                    if (!config.lowTokenMode) {
                        appendLine("Ground: ${compactId(context.blockUnder)}")
                    }
                    val sensoryPrompt = context.sensoryData.toPromptString(config.lowTokenMode)
                    if (sensoryPrompt.isNotBlank()) {
                        appendLine(sensoryPrompt)
                    }
                }

                if (!config.lowTokenMode && config.outputWorldContext) {
                    context.specialBlocks.takeIfUseful()?.let {
                        appendLine("Special blocks: $it")
                    }
                }

                if (!config.lowTokenMode && config.outputMobsContext) {
                    context.nearbyMobs.takeIfUseful()?.let {
                        appendLine("Nearby mobs: $it")
                    }
                }

                if (!config.lowTokenMode && config.outputWorldContext) {
                    context.nearbyItems.takeIfUseful()?.let { items ->
                        appendLine("Ground items: $items")



                    }
                }

                if (config.outputWorldContext) {
                    val playerParts = mutableListOf<String>()
                    playerParts += "HP ${context.health}/${context.maxHealth}"
                    context.mainHand.takeIfUseful()?.let {
                        playerParts += "Main hand: ${compactId(it)}"
                    }
                    findLookedAtPokemonName(
                        player,
                        activePokemon,
                        context.nearbyPokemonEntities + selectedPastureEntities + context.nearbyOtherPlayerPokemonEntities,
                        reversePokemonAliasMap[player.uuid] ?: emptyMap()
                    )?.let {
                        playerParts += "Looking at: $it"
                    }
                    val playerStates = mutableListOf<String>()
                    when {
                        player.isUnderWater -> playerStates += "underwater"
                        player.isInWater -> playerStates += "in water"
                    }
                    if (player.isInLava) playerStates += "in lava"
                    if (player.isOnFire) playerStates += "on fire"
                    if (playerStates.isNotEmpty()) {
                        playerParts += "State: ${playerStates.joinToString(", ")}"
                    }
                    val playerEffects = player.activeEffects
                        .mapNotNull { it.effect.unwrapKey().map { key -> key.location().path }.orElse(null) }
                        .distinct()
                        .take(4)
                    if (playerEffects.isNotEmpty()) {
                        playerParts += "Effects: ${playerEffects.joinToString(", ")}"
                    }
                    appendLine("Player: ${playerParts.joinToString(" | ")}")
                }
                appendLine()
            }

            if (false)
            if (recommendedTopics == null) {
                appendLine("[WORLD CONTEXT]")
                if (config.outputWorldContext) {
                    val worldParts = mutableListOf<String>()
                    worldParts += compactId(context.biome)
                    context.weather.let { worldParts += it }
                    context.dimension.let { worldParts += it }
                    context.timeLabel.let { worldParts += it }
                    appendLine("World: ${worldParts.joinToString(" | ")}")
                    if (!config.lowTokenMode) {
                        appendLine("Ground: ${compactId(context.blockUnder)}")
                    }
                    val sensoryPrompt = context.sensoryData.toPromptString(config.lowTokenMode)
                    if (sensoryPrompt.isNotBlank()) {
                        appendLine(sensoryPrompt)
                    }
                }

                if (!config.lowTokenMode && config.outputMobsContext) {
                    context.nearbyMobs.takeIfUseful()?.let {
                        appendLine("Nearby mobs: $it")
                    }
                }

                if (config.outputWorldContext) {
                    val playerParts = mutableListOf<String>()
                    playerParts += "HP ${context.health}/${context.maxHealth}"
                    context.mainHand.takeIfUseful()?.let {
                        playerParts += "Main hand: ${compactId(it)}"
                    }
                    appendLine("Player: ${playerParts.joinToString(" | ")}")
                }
                appendLine()
            }

            // Unavailable Pokemon
            appendLine("[UNAVAILABLE POKEMON]")
            val allPartyPokemon = PokemonQuery.getAllPokemon(player)
            val unavailableCount = allPartyPokemon.count {
                (it.uuid !in activeUuids && !PokemonQuery.isShoulderMounted(player, it)) || PokemonQuery.isPokemonSleeping(it) || it.currentHealth <= 0
            }
            if (unavailableCount == 0) {
                appendLine("none")
            } else {
                allPartyPokemon.forEach { p ->
                    if (p.uuid in activeUuids || (PokemonQuery.isShoulderMounted(player, p) && p.currentHealth > 0 && !PokemonQuery.isPokemonSleeping(p))) {
                        return@forEach
                    }
                    val name = p.nickname?.string ?: p.species.name
                    if (PokemonQuery.isPokemonSleeping(p)) {
                        appendLine("$name is SLEEPING, unable to talk or interact.")
                        return@forEach
                    }
                    if (p.currentHealth <= 0) {
                        appendLine("$name is FAINTED, unable to talk or interact.")
                        return@forEach
                    }
                    appendLine("$name is STORED, unable to talk or interact.")
                }
            }
            appendLine()

            if (hasTalkOrActionRestriction) {
                appendLine("[RESTRICTIONS]")
                appendLine("- Strictly respect individual Pokémon restrictions: if marked with 'Cannot talk', do NOT generate speech lines for it. If marked with 'Cannot execute actions', do NOT generate # action commands for it.")
            }
        }.trim()
    }

    fun buildBackgroundResolutionPrompt(
        player: ServerPlayer,
        pokemons: List<Pokemon>,
        playerMessage: String,
        stage1Response: String,
        flags: Set<String> = emptySet(),
        includeRecap: Boolean = config.enableRecap
    ): String {
        val shoulderPokemon = PokemonQuery.getAllPokemon(player)
            .filter { it.currentHealth > 0 && PokemonQuery.isShoulderMounted(player, it) }
        val activePokemon = (pokemons + shoulderPokemon).distinctBy { it.uuid }

        val aliases = pokemonAliasMap[player.uuid] ?: emptyMap()
        val reverseAliases = reversePokemonAliasMap[player.uuid] ?: emptyMap()

        return buildString {
            appendLine("##STAGE 2 BACKGROUND STATE RESOLUTION##")
            appendLine()

            val allowedTagList = mutableListOf<String>()

            appendLine("[PLAYER_MESSAGE]")
            appendLine(playerMessage.trim().ifBlank { "..." })
            appendLine()

            appendLine("[STAGE1_AI_RESPONSE]")
            appendLine(stage1Response.trim().ifBlank { "..." })
            appendLine()

            // Active Quests & Scoring: Only append if [FLAG: QUEST] is present
            val activeQuests = CobblebrainWorldSave.getActiveQuests(player)
            if (activeQuests.isEmpty() && config.outputQuests && "QUEST" in flags) {
                allowedTagList += "&START_QUEST:"
                appendLine("[QUEST SYSTEM]")
                appendLine("If the dialogue naturally formed a quest or request for help:")
                appendLine("Format: &START_QUEST:<PokemonName>:<TYPE> (types: ITEM, BATTLE, TREASURE, ADVICE)")
                appendLine()
            }
            val hasAdviceScoring = activeQuests.isNotEmpty() && config.outputQuests && "QUEST" in flags &&
                activeQuests.any { it.get("type")?.asString == "ADVICE" }
            if (activeQuests.isNotEmpty() && config.outputQuests && "QUEST" in flags) {
                if (hasAdviceScoring) {
                    allowedTagList += "#SCORE:"
                }
                appendLine("[ACTIVE QUESTS]")
                activeQuests.forEach { q ->
                    val type = q.get("type").asString
                    val summary = q.get("questSummary")?.asString ?: "No summary"
                    val storyId = q.get("storyId")?.asString ?: "generic"
                    val slot = if (storyId != "generic") "STORY" else "SECONDARY"

                    val goalInfo = when (type) {
                        "BATTLE" -> "Goal: Defeat ${q.get("targetSpecies").asString}"
                        "ITEM" -> "Goal: Collect ${q.get("amount").asInt}x ${q.get("target").asString}"
                        "ADVICE" -> {
                            val points = q.get("points")?.asInt ?: 0
                            val issue = q.get("issue")?.asString ?: "their problem"
                            "Goal: Help with advice about '$issue' | Progress: $points/5 | MANDATORY: Output #SCORE:+X or #SCORE:-X based on player's advice"
                        }
                        "LOCATION", "TREASURE" -> {
                            val tx = q.get("targetX").asInt
                            val ty = q.get("targetY").asInt
                            val tz = q.get("targetZ").asInt
                            "Goal: Go to ($tx, $ty, $tz)"
                        }
                        else -> ""
                    }
                    appendLine("- Type: $type | Slot: $slot | $goalInfo | Summary: $summary")
                }
                appendLine()
            }

            // Personality & Character Development (Traits, Quirks, Evolutions, Replacements)
            val includePersonalitySection = config.enableTraits && ("TRAIT" in flags || "QUIRK" in flags)
            if (includePersonalitySection) {
                allowedTagList.addAll(listOf("&TRAIT:", "&QUIRK:", "&REPLACE_TRAIT:", "&REPLACE_QUIRK:"))
                if (config.maxAiLikes > 0) allowedTagList += "&LIKE:"
                if (config.maxAiDislikes > 0) allowedTagList += "&DISLIKE:"
                appendLine("[PERSONALITY & CHARACTER DEVELOPMENT]")
                appendLine("Current Traits and Quirks for participating Pokémon:")
                activePokemon.forEach { p ->
                    val displayName = reverseAliases[p.uuid] ?: p.nickname?.string?.takeIf { it.isNotBlank() } ?: p.species.name
                    val personality = MemorySystem.loadPersonality(p.uuid.toString(), displayName)
                    if (!personality.effectiveCanUpdatePersonality) {
                        appendLine("- $displayName | Personality update LOCKED (do not add or change traits/quirks)")
                        return@forEach
                    }
                    val freeTraits = personality.traits.size < 2
                    val freeQuirks = personality.quirks.size < 2
                    val traitStatus = if (freeTraits) "open (${personality.traits.size}/2)" else "full (2/2)"
                    val quirkStatus = if (freeQuirks) "open (${personality.quirks.size}/2)" else "full (2/2)"

                    appendLine("- $displayName | Traits: $traitStatus | Quirks: $quirkStatus")
                    if (personality.traits.isNotEmpty()) {
                        val traitDesc = personality.traits.joinToString(", ") { trait ->
                            if (personality.effectiveLockedTraits.any { it.equals(trait, ignoreCase = true) }) {
                                "$trait (LOCKED - permanent, do not replace)"
                            } else {
                                trait
                            }
                        }
                        appendLine("  Current traits: $traitDesc")
                    }
                    if (personality.quirks.isNotEmpty()) {
                        val quirkDesc = personality.quirks.joinToString(", ") { quirk ->
                            if (personality.effectiveLockedQuirks.any { it.equals(quirk, ignoreCase = true) }) {
                                "$quirk (LOCKED - permanent, do not replace)"
                            } else {
                                quirk
                            }
                        }
                        appendLine("  Current quirks: $quirkDesc")
                    }
                    if (personality.likes.isNotEmpty()) {
                        val likesDesc = personality.likes.joinToString(", ") { like ->
                            if (personality.effectiveLockedLikes.any { it.equals(like, ignoreCase = true) }) {
                                "$like (LOCKED - permanent)"
                            } else {
                                like
                            }
                        }
                        val likesLimit = if (config.maxAiLikes > 0) " (${personality.likes.size}/${config.maxAiLikes})" else ""
                        appendLine("  Current likes: $likesDesc$likesLimit")
                    }
                    if (personality.dislikes.isNotEmpty()) {
                        val dislikesDesc = personality.dislikes.joinToString(", ") { dislike ->
                            if (personality.effectiveLockedDislikes.any { it.equals(dislike, ignoreCase = true) }) {
                                "$dislike (LOCKED - permanent)"
                            } else {
                                dislike
                            }
                        }
                        val dislikesLimit = if (config.maxAiDislikes > 0) " (${personality.dislikes.size}/${config.maxAiDislikes})" else ""
                        appendLine("  Current dislikes: $dislikesDesc$dislikesLimit")
                    }
                }
                appendLine()
                appendLine("Rules:")
                appendLine("- Only generate updates if a major narrative turning point or profound character arc occurred.")
                appendLine("- If slots are open (< 2/2), you may add a new trait/quirk using &TRAIT: or &QUIRK:.")
                appendLine("- If slots are full (2/2) or an existing trait/quirk evolved/changed, replace it using &REPLACE_TRAIT: or &REPLACE_QUIRK:.")
                appendLine("- NEVER replace, evolve, or change any trait or quirk labeled with (LOCKED - permanent, do not replace).")
                appendLine("- Must be a single word or short phrase (maximum 2-3 words, e.g. \"Analytical\", \"Loves sweet berries\"). Never write full sentences or explanations.")
                appendLine("- Traits and quirks must be discoverable through dialogue, opinions, reactions, or behavioral habits.")
                appendLine("- NEVER use visual-only, sound-only, or animation-only traits/quirks.")
                if (config.maxAiLikes > 0 || config.maxAiDislikes > 0) {
                    appendLine("- If a Pokémon clearly reveals a genuine like or dislike in dialogue, you may record it with &LIKE: (max ${config.maxAiLikes}) or &DISLIKE: (max ${config.maxAiDislikes}) (never add if locked, full, or duplicate).")
                }
                appendLine()
                appendLine("Format:")
                appendLine("  Adding new: &TRAIT:<PokemonName>:<NewTrait>")
                appendLine("  Adding new: &QUIRK:<PokemonName>:<NewQuirk>")
                appendLine("  Evolving/Replacing: &REPLACE_TRAIT:<PokemonName>:<OldTrait>-><NewTrait>")
                appendLine("  Evolving/Replacing: &REPLACE_QUIRK:<PokemonName>:<OldQuirk>-><NewQuirk>")
                if (config.maxAiLikes > 0) appendLine("  Adding like: &LIKE:<PokemonName>:<item or activity>")
                if (config.maxAiDislikes > 0) appendLine("  Adding dislike: &DISLIKE:<PokemonName>:<item or activity>")
                appendLine()
            }

            // Friendship Settings: Only append if [FLAG: FRIENDSHIP] is present and enabled
            if (config.outputFriendship && (config.increaseFriendship || config.decreaseFriendship) && "FRIENDSHIP" in flags) {
                allowedTagList += "%<PokemonName>:<delta>"
                appendLine("[FRIENDSHIP]")
                appendLine("plus=${config.increaseFriendship}")
                appendLine("minus=${config.decreaseFriendship}")
                val rangeDesc = when {
                    config.increaseFriendship && config.decreaseFriendship -> "between -5 and +5"
                    config.increaseFriendship -> "between +1 and +5 (negative delta is DISABLED: only positive or 0)"
                    else -> "between -5 and -1 (positive delta is DISABLED: only negative or 0)"
                }
                appendLine("Format: %<PokemonName>:<delta> (Where <delta> is an integer $rangeDesc) (Only output if the interaction was meaningful)")
                appendLine()
            }

            // Memory Diary Creation: Based on outputMemories ("OFF", "AVERAGE", "HIGH")
            val memMode = config.outputMemories.uppercase()
            val memoryFlagged = "MEMORY" in flags
            val includeMemoryDiary = memMode == "HIGH" || (memMode != "OFF" && memoryFlagged)
            if (includeMemoryDiary) {
                allowedTagList += "&MEMORY:"
                val isHigh = (memMode == "HIGH")
                appendLine("[MEMORY DIARY]")
                when {
                    isHigh -> appendLine("MANDATORY: You must generate a memorable summary (&MEMORY:) of this interaction for each participating Pokémon:")
                    else -> appendLine("IMPORTANT: This interaction was flagged as memorable. Generate a lasting memory (&MEMORY:) for each participating Pokémon involved:")
                }
                appendLine("Format: &MEMORY:<PokemonName>:<MemoryText>|<5 to 7 comma-separated keywords>")
                appendLine()
            }

            // Guaranteed Catch: Only append if [FLAG: CATCH] is present AND wild Pokémon are actually nearby in dialogue range
            val nearbyWildInDialogue = collectWorldContext(player).nearbyPokemonEntities.filter {
                isTrulyWildPokemonEntity(it) && it.isAlive && !it.isRemoved
            }
            val includeCatch = config.outputGuaranteedCatch && "CATCH" in flags && nearbyWildInDialogue.isNotEmpty()
            if (includeCatch) {
                allowedTagList += "!<WildPokemonName>"
                val eligibleWildNames = nearbyWildInDialogue.map { e ->
                    reverseAliases[e.pokemon.uuid] ?: reverseAliases[e.uuid] ?: e.pokemon.species.name
                }.distinct().joinToString(", ")
                appendLine("[GUARANTEED CATCH]")
                appendLine("Eligible nearby wild Pokémon: $eligibleWildNames")
                appendLine("Format: !<PokemonName> (ONLY for an eligible wild Pokémon above that explicitly agreed to join the trainer)")
                appendLine()
            }

            val shouldIncludeRecap = config.enableRecap && includeRecap
            if (shouldIncludeRecap) {
                allowedTagList.addAll(listOf("&STORY_RECAP:", "&CHAR_RECAP:"))
                appendLine("[RECAP SYSTEM]")
                appendLine("Record strictly what you directly observed in this conversation:")
                appendLine("- Story Recap: In 1-2 concise sentences, summarize the events, topics discussed, and immediate plans established in this conversation.")
                appendLine("  Format: &STORY_RECAP:<observed event and conversation summary>")
                appendLine("- Character About (&CHAR_RECAP): 1 short behavioral sentence (max ~25 words / 160 characters) describing how the Pokémon acts, speaks, and treats the trainer (never invent lore). Keep it grounded in the Pokémon's Nature—do not let a single brief mood or one-off remark override its Nature. It REPLACES the previous About completely—do NOT append to it.")
                appendLine("  Format: &CHAR_RECAP:<PokemonName>:<1 short behavioral sentence>")
                appendLine("  Current About status for participating Pokémon:")
                activePokemon.forEach { p ->
                    val displayName = reverseAliases[p.uuid] ?: p.nickname?.string?.takeIf { it.isNotBlank() } ?: p.species.name
                    val natureName = p.effectiveNature.name.path
                    val personality = MemorySystem.loadPersonality(p.uuid.toString(), displayName)
                    when {
                        !personality.effectiveCanUpdatePersonality || !personality.effectiveAllowAiEditAbout ->
                            appendLine("  - $displayName (Nature: $natureName) | LOCKED (do NOT output &CHAR_RECAP for this Pokémon)")
                        personality.about.isBlank() ->
                            appendLine("  - $displayName (Nature: $natureName) | Current About: (empty — generate initial 1-sentence About aligned with its Nature and observed behavior)")
                        else ->
                            appendLine("  - $displayName (Nature: $natureName) | Current About: \"${personality.about}\" (ONLY rewrite if new behavior/nuance emerged; otherwise omit &CHAR_RECAP)")
                    }
                }
                appendLine()
            }

            if (allowedTagList.isEmpty()) {
                return ""
            }

            appendLine("##OUTPUT RULES##")
            val allowedTags = allowedTagList.joinToString(", ")
            if (allowedTags.isNotEmpty()) {
                appendLine("- Output ONLY state update tags ($allowedTags).")
            }
            appendLine("- Output exactly ONE tag per line per Pokémon. NEVER combine multiple Pokémon on the same line with semicolons or commas.")
            if (includePersonalitySection) {
                appendLine("  Example correct format:")
                appendLine("  &TRAIT:Squirtle:Energetic")
                appendLine("  &TRAIT:Farfetch’d:Vigilant")
            }
            appendLine("- Do NOT generate conversational dialogue, roleplay, or greetings in this response.")
            if (shouldIncludeRecap) {
                appendLine("- Mandatory: &STORY_RECAP: must always be generated. Generate &CHAR_RECAP: for unlocked Pokémon with empty About or meaningful behavioral evolution. For all other systems, if no updates are needed, leave them empty.")
            } else {
                appendLine("- If no state updates are needed, leave output empty.")
            }
            if (config.outputMemories.equals("HIGH", ignoreCase = true) || (!config.outputMemories.equals("OFF", ignoreCase = true) && "MEMORY" in flags)) {
                appendLine("- Mandatory: &MEMORY: must be generated for this interaction.")
            }
            if (hasAdviceScoring) {
                appendLine("- Mandatory: #SCORE:+X or #SCORE:-X (integer from -3 to +3) MUST be generated to evaluate the player's advice for the active ADVICE quest.")
            }
        }.trim()
    }

    fun buildPrompt(
        player: ServerPlayer,
        pokemons: List<Pokemon>,
        moreText: String,
        forcedRelevantMemory: String? = null,
        recommendedTopics: List<String>? = null
    ): String {
        lastPlayerMessage[player.uuid] = if (recommendedTopics != null) "[SPONTANEOUS DIALOGUE]" else moreText.substringBefore("[QUEST EVENT]").trim()
        if (config.optimizedMode) {
            return buildForegroundPrompt(player, pokemons, moreText, forcedRelevantMemory, recommendedTopics)
        }
        return buildMonolithicLegacyPrompt(player, pokemons, moreText, forcedRelevantMemory, recommendedTopics)
    }

    fun buildMonolithicLegacyPrompt(
        player: ServerPlayer,
        pokemons: List<Pokemon>,
        moreText: String,
        forcedRelevantMemory: String? = null,
        recommendedTopics: List<String>? = null
    ): String {
        val shoulderPokemon = PokemonQuery.getAllPokemon(player)
            .filter {
                it.currentHealth > 0 && !PokemonQuery.isPokemonSleeping(it) && PokemonQuery.isShoulderMounted(player, it)
            }
        val activePokemon = (pokemons.filter {
            !PokemonQuery.isPokemonSleeping(it)
        } + shoulderPokemon).distinctBy { it.uuid }
        val activeUuids = activePokemon.map { it.uuid }.toSet()

        generatePokemonAliases(player, activePokemon)
        val context = collectWorldContext(player)

        // RESET MAPS
        pokemonAliasMap[player.uuid] = mutableMapOf()
        reversePokemonAliasMap[player.uuid] = mutableMapOf()

        // ALL PARTICIPATING POKÉMON
        val allPokemon = activePokemon
        val nameCounters = mutableMapOf<String, Int>()

        allPokemon.forEach { pokemon ->
            val rawName = pokemon.nickname?.string?.takeIf { it.isNotBlank() } ?: pokemon.species.resourceIdentifier.path
            val baseName = rawName.replaceFirstChar { it.uppercase() }
            val current = nameCounters.getOrDefault(baseName, 0) + 1
            nameCounters[baseName] = current

            val sameNameCount = activePokemon.count {
                val otherRaw = it.nickname?.string?.takeIf { n -> n.isNotBlank() } ?: it.species.resourceIdentifier.path
                otherRaw.replaceFirstChar { c -> c.uppercase() } == baseName
            }

            val displayName = if (sameNameCount <= 1) baseName else "$baseName#$current"
            pokemonAliasMap[player.uuid]?.put(displayName, pokemon.uuid)
            if (displayName.contains("#")) {
                pokemonAliasMap[player.uuid]?.putIfAbsent(baseName, pokemon.uuid)
            }
            reversePokemonAliasMap[player.uuid]?.put(pokemon.uuid, displayName)
            pokemon.entity?.uuid?.let { reversePokemonAliasMap[player.uuid]?.put(it, displayName) }
        }

        context.nearbyPokemonEntities.forEach { entity ->
            val poke = entity.pokemon
            val rawName = poke.nickname?.string?.takeIf { it.isNotBlank() } ?: poke.species.resourceIdentifier.path
            val baseName = rawName.replaceFirstChar { it.uppercase() }
            val eUuid4 = entity.uuid.toString().substring(0, 4)
            val pUuid4 = poke.uuid.toString().substring(0, 4)

            val wildNameEntity = "${baseName}_$eUuid4"
            val wildNamePoke = "${baseName}_$pUuid4"
            pokemonAliasMap[player.uuid]?.put(wildNameEntity, poke.uuid)
            pokemonAliasMap[player.uuid]?.put(wildNamePoke, poke.uuid)
            if (pokemonAliasMap[player.uuid]?.containsKey(baseName) != true) {
                pokemonAliasMap[player.uuid]?.put(baseName, poke.uuid)
            }
            reversePokemonAliasMap[player.uuid]?.put(poke.uuid, wildNameEntity)
            reversePokemonAliasMap[player.uuid]?.put(entity.uuid, wildNameEntity)
        }

        val selectedPastureEntities = selectPasturePokemonForPrompt(player, context.nearbyPastureEntities, moreText)
        val selectedPasturePokemon = selectedPastureEntities.map { it.pokemon }
        registerPastureAliases(player, activePokemon, selectedPastureEntities)
        activeSharedDialogues.remove(player.uuid)

        val playerIdRadius = maxOf(
            32.0,
            PlayerNicknameManager.getChatListenDistance(player.uuid).toDouble(),
            PlayerNicknameManager.getInteractionRadius(player.uuid)
        )
        val nearbyPlayers = player.server.playerList.players.filter {
            it == player || (it.level() == player.level() && it.distanceTo(player) <= playerIdRadius)
        }
        // --- RETRIEVAL AND MEMORIES LOGIC ---
        val keywords = moreText.lowercase()
            .split(Regex("[^a-zA-Z0-9áéíóúâêîôûãõç\\-]+"))
            .filter { it.length >= 3 }
            .toSet()

        val teamPokemon = activePokemon.filter { it.currentHealth > 0 && !PokemonQuery.isPokemonSleeping(it) }
        val pastureUuids = selectedPasturePokemon.map { it.uuid }.toSet()
        val nearbyPokemon = context.nearbyPokemonEntities
            .filter { !it.isSleeping && !PokemonQuery.isPokemonSleeping(it.pokemon) }
            .map { it.pokemon }
            .filter { it.currentHealth > 0 && it.uuid !in activeUuids && it.uuid !in pastureUuids }
        val participatingPokemon = (teamPokemon + selectedPasturePokemon + nearbyPokemon).distinctBy { it.uuid }.take(10)
        val participantsUuids = participatingPokemon.map { it.uuid.toString() }.toSet()

        val pokemonCount = participatingPokemon.size.coerceAtLeast(1)
        val maxTotalCandidates = config.baseCandidateMemories + ((pokemonCount - 1) * 7)
        val quotaPerPokemon = maxTotalCandidates / pokemonCount

        val candidateMemoriesPerPoke = mutableMapOf<String, MutableList<Memory>>()
        participatingPokemon.forEach { p ->
            val displayName = p.nickname?.string?.takeIf { it.isNotBlank() } ?: p.species.name
            val loaded = MemorySystem.loadMemories(p.uuid.toString(), displayName)
            candidateMemoriesPerPoke[p.uuid.toString()] = loaded.toMutableList()
        }

        // Separate favorite memories and normal candidate memories
        val allLoadedMemories = candidateMemoriesPerPoke.values.flatten()
        val allFavoriteMemories = allLoadedMemories.filter { it.isFavorite }

        val recentInteractions = serverLastInteractions[player.uuid] ?: emptyList()
        val currentTick = player.server.tickCount

        fun scoreMemory(m: Memory): Int {
            var score = 0
            val matchCount = m.keywords.count { it.lowercase() in keywords }
            score += matchCount

            val playerMsgWords = m.playerMessage.lowercase().split(Regex("[^a-zA-Z0-9áéíóúâêîôûãõç\\-]+")).filter { it.length >= 3 }.toSet()
            val playerMsgMatchCount = playerMsgWords.count { it in keywords }
            score += playerMsgMatchCount * 2

            val memoryWords = m.memory.lowercase().split(Regex("[^a-zA-Z0-9áéíóúâêîôûãõç\\-]+")).filter { it.length >= 3 }.toSet()
            val memoryMatchCount = memoryWords.count { it in keywords }
            score += memoryMatchCount

            val activeParticipantsCount = m.participants.count { it in participantsUuids }
            score += activeParticipantsCount * 2

            if (currentTick - m.createdTick < 100000) {
                score += 2
            }

            if (activeParticipantsCount > 1) {
                score += 1
            }

            // Check similarity with LAST_INTERACTIONS (recent summaries on server)
            val mWords = m.memory.lowercase().split(Regex("\\W+")).filter { it.length > 3 }.toSet()
            var overlapWithLastInteractions = false
            for (interaction in recentInteractions) {
                val interactionWords = interaction.lowercase().split(Regex("\\W+")).filter { it.length > 3 }.toSet()
                val intersection = mWords.intersect(interactionWords).size
                val union = mWords.union(interactionWords).size
                val jaccard = if (union > 0) intersection.toDouble() / union else 0.0
                if (jaccard > 0.5) {
                    overlapWithLastInteractions = true
                    break
                }

                val keywordsInInteraction = m.keywords.count { it in interaction.lowercase() }
                if (m.keywords.isNotEmpty() && keywordsInInteraction.toDouble() / m.keywords.size > 0.6) {
                    overlapWithLastInteractions = true
                    break
                }
            }

            if (overlapWithLastInteractions) {
                println("repetição detectada")
                score -= 10
            }

            return score
        }

        // Rank favorite memories by context relevance score and select top N favorite slots
        val selectedFavoriteMemories = allFavoriteMemories
            .map { it to scoreMemory(it) }
            .sortedWith(compareByDescending<Pair<Memory, Int>> { it.second }.thenByDescending { it.first.createdTick })
            .take(config.favoriteMemorySlots)
            .map { it.first }

        // Normal memories (excluding favorites) enter standard quota & diversity scoring
        val recentMemoryKeys = getRecentMemoryKeys(player.uuid)
        val normalCandidateMemoriesPerPoke = candidateMemoriesPerPoke.mapValues { (pokeUuidStr, list) ->
            list.filter { !it.isFavorite && "$pokeUuidStr|${it.memory}" !in recentMemoryKeys }.toMutableList()
        }

        // Rank memories individually per Pokémon and apply equal quota
        val equalizedCandidates = mutableListOf<Pair<Memory, Int>>()
        val leftoverMemories = mutableListOf<Pair<Memory, Int>>()

        normalCandidateMemoriesPerPoke.values.forEach { pokeMemories ->
            val sorted = pokeMemories.map { it to scoreMemory(it) }
                .sortedWith(compareByDescending<Pair<Memory, Int>> { it.second }.thenByDescending { it.first.createdTick })

            val taken = sorted.take(quotaPerPokemon)
            val left = sorted.drop(quotaPerPokemon)

            equalizedCandidates.addAll(taken)
            leftoverMemories.addAll(left)
        }

        // If total space remains (e.g. a Pokémon had fewer memories than its quota), fill with top leftovers
        if (equalizedCandidates.size < maxTotalCandidates && leftoverMemories.isNotEmpty()) {
            val remainingSlots = maxTotalCandidates - equalizedCandidates.size
            val sortedLeftovers = leftoverMemories.sortedWith(compareByDescending<Pair<Memory, Int>> { it.second }.thenByDescending { it.first.createdTick })
            equalizedCandidates.addAll(sortedLeftovers.take(remainingSlots))
        }

        val scoredMemories = equalizedCandidates.sortedWith(compareByDescending<Pair<Memory, Int>> { it.second }.thenByDescending { it.first.createdTick })

        // Common stopwords in PT/EN to prevent false similarity
        val stopWords = setOf(
            "para", "com", "que", "como", "mais", "sobre", "quando", "depois", "eles", "elas", "essa", "esse",
            "esta", "este", "muito", "mesmo", "ainda", "assim", "agora", "aqui", "onde", "quem", "qual",
            "with", "from", "that", "this", "they", "them", "then", "there", "where", "when", "about", "more"
        )

        // Active participant names to filter from text comparisons
        val participantNames = participatingPokemon.map { (it.nickname?.string?.takeIf { s -> s.isNotBlank() } ?: it.species.name).lowercase() }.toSet() +
                setOf(player.name.string.lowercase())

        fun extractMeaningfulWords(text: String): Set<String> {
            return text.lowercase()
                .split(Regex("\\W+"))
                .filter { it.length > 2 && it !in stopWords && it !in participantNames }
                .toSet()
        }

        // 2. Diversity filter
        val selectedMemories = mutableListOf<Memory>()
        val selectedKeywords = mutableSetOf<String>()
        val selectedTexts = mutableListOf<String>()

        for ((m, score) in scoredMemories.filter { it.second >= 2 }) {
            val words2 = extractMeaningfulWords(m.memory)
            val isTooSimilarText = selectedTexts.any { existingText ->
                val words1 = extractMeaningfulWords(existingText)
                val intersection = words1.intersect(words2).size
                val union = words1.union(words2).size
                val jaccard = if (union > 0) intersection.toDouble() / union else 0.0
                jaccard > 0.38
            }

            val overlapCount = m.keywords.count { it in selectedKeywords }
            val isTooSimilarKeywords = m.keywords.isNotEmpty() && (overlapCount.toDouble() / m.keywords.size > 0.7)

            if (!isTooSimilarText && !isTooSimilarKeywords) {
                if (selectedMemories.size < config.maxRelevantMemories) {
                    selectedMemories.add(m)
                    selectedKeywords.addAll(m.keywords)
                    selectedTexts.add(m.memory)
                }
            }
        }

        fun resolveParticipantName(uuidStr: String): String {
            val uuid = try { UUID.fromString(uuidStr) } catch (e: Exception) { null } ?: return uuidStr.take(5)
            val alias = reversePokemonAliasMap[player.uuid]?.get(uuid)
            if (alias != null) return alias

            val partyPoke = PokemonQuery.getAllPokemon(player).find { it.uuid == uuid }
            if (partyPoke != null) {
                return partyPoke.nickname?.string?.takeIf { it.isNotBlank() } ?: partyPoke.species.name
            }
            
            val level = player.serverLevel()
            val entity = level.getEntity(uuid)
            if (entity is PokemonEntity) {
                val poke = entity.pokemon
                return poke.nickname?.string?.takeIf { it.isNotBlank() } ?: poke.species.name
            }

            return "Pokémon (${uuidStr.take(5)})"
        }

        return buildString {
            if (recommendedTopics == null) {
                if (selectedFavoriteMemories.isNotEmpty()) {
                    appendLine("[FAVORITE MEMORIES]")
                    selectedFavoriteMemories.forEach { m ->
                        val partsStr = m.participants.joinToString(", ") { resolveParticipantName(it) }
                        appendLine("- Memory: ${m.memory} (Participants: $partsStr) | Keywords: ${m.keywords.joinToString(", ")}")
                    }
                    appendLine()
                }

                when {
                    forcedRelevantMemory != null -> {
                        appendLine("[RELEVANT MEMORIES]")
                        if (forcedRelevantMemory == "NO_MEMORY") {
                            appendLine("NO_MEMORY")
                        } else {
                            appendLine("- Memory: $forcedRelevantMemory")
                        }
                        appendLine()
                    }
                    config.enableAiMemoryRetrieval -> {
                        val aiCandidates = scoredMemories.take(maxTotalCandidates)
                        appendLine("[CANDIDATE_MEMORIES]")
                        appendLine("PLAYER_MESSAGE:${moreText.trim()}")
                        aiCandidates.forEachIndexed { idx, (m, _) ->
                            appendLine("${idx + 1}. ${m.memory}")
                        }
                        appendLine("[/CANDIDATE_MEMORIES]")
                        appendLine()
                    }
                    selectedMemories.isNotEmpty() -> {
                        appendLine("[RELEVANT MEMORIES]")
                        selectedMemories.forEach { m ->
                            val partsStr = m.participants.joinToString(", ") { resolveParticipantName(it) }
                            appendLine("- Memory: ${m.memory} (Participants: $partsStr) | Keywords: ${m.keywords.joinToString(", ")}")
                        }
                        appendLine()
                    }
                }
            }

            fun String?.takeIfUseful(): String? {
                val cleaned = this?.trim() ?: return null

                return when (cleaned.lowercase()) {
                    "", "null", "nenhum", "vazio", "false", "none" -> null
                    else -> cleaned
                }
            }

            fun compactId(id: String?): String {
                if (id == null) return "unknown"

                return id
                    .substringAfterLast(":")
                    .substringAfterLast(".")
            }

            temporaryFeedback[player.uuid]
                ?.takeIf { it.isNotEmpty() }
                ?.let { feedbacks ->
                    appendLine("[RECENT FEEDBACK]")
                    feedbacks.forEach {
                        appendLine("- ${it.text}")
                    }
                    appendLine()
                }

            // Inject recent events for all active Pokémon (only in normal conversation)
            if (recommendedTopics == null) {
                val recentEvents = RecentEventsSystem.getAndClearEvents(activeUuids.toList())
                if (recentEvents.isNotEmpty()) {
                    appendLine("[RECENT EVENTS]")
                    recentEvents.forEach { appendLine("- $it") }
                    appendLine()
                }
            }

            appendLine("[PLAYER IDS]")
            val ownerPreferred = PlayerNicknameManager.get(player.uuid, player.name.string)
            appendLine("$ownerPreferred (${player.name.string}) [OWNER]")

            nearbyPlayers.forEach { other ->
                val otherPreferred = PlayerNicknameManager.get(other.uuid, other.name.string)
                appendLine("$otherPreferred (${other.name.string})")
            }
            appendLine()

            // Inject last session summary when joining (count == 0) and every 10 prompts
            val sessionSummary = CobblebrainWorldSave.getSessionSummary(player.uuid.toString())
            if (sessionSummary != null && config.enableRecap && shouldIncludeSessionRecap(player.uuid, incrementCounter = true)) {
                appendLine("[LAST SESSION RECAP]")
                appendLine(sessionSummary)
                appendLine()
            }

            if (recommendedTopics != null) {
                appendLine("[SPONTANEOUS POKÉMON CONVERSATION]")
                appendLine("The Pokémon are speaking autonomously with each other and/or with their trainer.")
                appendLine()
                appendLine("Topic & Character Guidelines:")
                appendLine("- Look at [LAST INTERACTIONS] and [RECOMMENDED TOPICS].")
                appendLine("- Choose a topic directly from [RECOMMENDED TOPICS] (continue [LAST INTERACTIONS] only if the Pokémon involved are still present in [ACTIVE POKEMON] or [NEARBY POKEMON], otherwise pick a new topic from [RECOMMENDED TOPICS]) that best fits each Pokémon's nature, traits, and the significance of recent events:")
                appendLine("  * If a high-impact event occurred recently (e.g. took heavy damage, fainted a strong foe, found treasure, nearby danger), prioritize reacting to that event from [RECOMMENDED TOPICS]!")
                appendLine("  * If recent events are minor or uneventful, choose the topic from [RECOMMENDED TOPICS] that best aligns with their nature and traits.")
                appendLine("- If commenting on a topic, keep it direct, casual, and in-character.")
                appendLine("- Keep the dialogue lively, casual, and creature-like.")
                appendLine()
                appendLine("[RECOMMENDED TOPICS]")
                recommendedTopics.forEach { appendLine("- $it") }
                appendLine()
            } else {
                appendLine("[PLAYER_MESSAGE]")
                appendLine(moreText.trim())
                appendLine()
            }

            // Injeta nota pendente (ex: abandono de quest) se houver
            val questNote = pendingQuestNote.remove(player.uuid)
            if (questNote != null) {
                appendLine("[IMPORTANT NOTE]")
                appendLine(questNote)
                appendLine()
            }
            
            // Quests
            val activeQuests = CobblebrainWorldSave.getActiveQuests(player)
            val displayedActiveQuests = if (moreText.contains("[QUEST EVENT]")) {
                activeQuests.filterNot { q ->
                    val qType = q.get("type")?.asString ?: ""
                    val qGiver = CobblebrainWorldSave.getGiverNameFromQuest(q)
                    moreText.contains("$qGiver has just started a $qType quest") ||
                        moreText.contains("$qGiver has just started an $qType quest")
                }
            } else {
                activeQuests
            }
            if (displayedActiveQuests.isNotEmpty() && config.outputQuests) {
                appendLine("[ACTIVE QUESTS]")
                appendLine("(Context only — mention active quests naturally when relevant or fitting a Pokémon's personality, without repeating them on every turn.)")
                displayedActiveQuests.forEach { q ->
                    val type = q.get("type").asString
                    val summary = q.get("questSummary")?.asString ?: "No summary"
                    val storyId = q.get("storyId")?.asString ?: "generic"
                    val slot = if (storyId != "generic") "STORY" else "SECONDARY"
                    
                    val goalInfo = when (type) {
                        "BATTLE" -> "Goal: Defeat ${q.get("targetSpecies").asString}"
                        "ITEM" -> "Goal: Collect ${q.get("amount").asInt}x ${q.get("target").asString}"
                        "ADVICE" -> {
                            val points = q.get("points")?.asInt ?: 0
                            val issue = q.get("issue")?.asString ?: "their problem"
                            "Goal: Help with advice about '$issue' | Progress: $points/5 | MANDATORY: Use #SCORE: +X or #SCORE: -X to reward/punish the player's advice"
                        }
                        "LOCATION", "TREASURE" -> {
                            val tx = q.get("targetX").asInt
                            val ty = q.get("targetY").asInt
                            val tz = q.get("targetZ").asInt
                            "Goal: Go to ($tx, $ty, $tz)"
                        }
                        else -> ""
                    }
                    
                    appendLine("- Type: $type | Slot: $slot | $goalInfo | Summary: $summary")
                }
                appendLine()
            }

            val genCandidateUuid = if (config.enableTraits && Random.nextDouble() < 0.01) {
                activePokemon.filter {
                    val displayName = it.nickname?.string?.takeIf { name -> name.isNotBlank() } ?: it.species.name
                    val personality = MemorySystem.loadPersonality(it.uuid.toString(), displayName)
                    (personality.traits.size < 2 || personality.quirks.size < 2) &&
                    (personality.traits.isNotEmpty() || personality.quirks.isNotEmpty())
                }.randomOrNull()?.uuid
            } else {
                null
            }

            appendLine("[ACTIVE POKEMON]")
            val nameCounters = mutableMapOf<String, Int>()
            if (activePokemon.isEmpty()) {
                if (selectedPastureEntities.isNotEmpty() || context.nearbyPokemonEntities.isNotEmpty()) {
                    appendLine("No party Pokémon are currently active, but nearby pasture/wild Pokémon listed below can still respond.")
                } else {
                    appendLine("No party Pokémon are currently active, so none will participate in the dialogue.")
                }
            } else {
                activePokemon.forEach { p ->
                    val allMoves = p.moveSet.getMoves().map { it.name }
                    val baseName = p.nickname?.string?.takeIf { it.isNotBlank() } ?: p.species.name
                    val currentCount = nameCounters.getOrDefault(baseName, 0) + 1
                    nameCounters[baseName] = currentCount

                    val sameNameCount = allPokemon.count {
                        val otherBase = it.nickname?.string?.takeIf { n -> n.isNotBlank() } ?: it.species.name
                        otherBase == baseName
                    }

                    val displayName = if (sameNameCount <= 1) {
                        baseName
                    } else {
                        "$baseName#$currentCount"
                    }

                    reversePokemonAliasMap.getOrPut(player.uuid) { mutableMapOf() }[p.uuid] = displayName
                    pokemonAliasMap.getOrPut(player.uuid) { mutableMapOf() }[displayName] = p.uuid

                    val parts = mutableListOf<String>()
                    parts += "Name: $displayName"
                    if (p.nickname != null) {
                        parts += "Species: ${p.species.name}"
                    }
                    parts += p.types.joinToString("/") { it.name }
                    parts += p.gender.toString()
                    if (p.currentHealth < p.maxHealth) {
                        parts += "HP: ${p.currentHealth}/${p.maxHealth}"
                    }
                    formatPokemonStatus(p)?.let { parts += "Status: $it" }
                    parts += "Lvl${p.level}"
                    val clientConf = try { vito.cobblebrain.config.ClientConfigHandler.clientConfig } catch (_: Throwable) { null }
                    if (clientConf?.showHunger == true) {
                        val fullnessPercent = ((p.currentFullness.toFloat() / p.getMaxFullness().toFloat()) * 100f).toInt()
                        val hungerState = when {
                            fullnessPercent < 10 -> "very hungry"
                            fullnessPercent <= 30 -> "hungry"
                            fullnessPercent <= 50 -> "normal"
                            fullnessPercent <= 80 -> "satisfied"
                            else -> "completely full"
                        }
                        parts += "$hungerState ($fullnessPercent%)"
                    }
                    parts += "Nature: ${p.effectiveNature.name.path}"
                    if (allMoves.isNotEmpty()) {
                        parts += "Moves: ${allMoves.joinToString(",")}"
                    }
                    val friendshipPercent = ((p.friendship.toFloat() / config.maxFriendship.toFloat()) * 100).toInt()
                    parts += "Friendship: $friendshipPercent%"
                    val pokeEntity = p.entity
                    val isShoulder = PokemonQuery.isShoulderMounted(player, p)
                    if (pokeEntity != null && pokeEntity.canFly() && (pokeEntity.isPokemonFlying || pokeEntity.isFlying()) && !pokeEntity.onGround()) {
                        parts += "Flying"
                    }
                    if (pokeEntity?.passengers?.any { it is ServerPlayer } == true) {
                        parts += "Mounted"
                    }
                    if (isShoulder) {
                        parts += "Riding player shoulder"
                    }
                    if (pokeEntity != null && !isShoulder && pokeEntity.level() == player.level()) {
                        if (pokeEntity.isInWater) parts += "In water"
                        if (pokeEntity.isInLava) parts += "In lava"
                        if (pokeEntity.isOnFire) parts += "On fire"
                        if (context.sensoryData.isRainingOutside &&
                            context.sensoryData.isSheltered &&
                            !context.sensoryData.isDirectlyRainingOnPlayer &&
                            pokeEntity.level().isRainingAt(pokeEntity.blockPosition())
                        ) {
                            parts += "Out in the rain"
                        }
                        val dy = pokeEntity.blockY - player.blockY
                        when {
                            dy <= -10 -> parts += "Far below player"
                            dy >= 10 -> parts += "Far above player"
                            pokeEntity.distanceToSqr(player) >= 400.0 -> parts += "Far from player"
                        }
                    }

                    appendLine(parts.joinToString(" | "))

                    // Load personality with displayName for lazy migration from Characteristics
                    val personality = MemorySystem.loadPersonality(p.uuid.toString(), displayName)

                    // Inline personality line: only emit if any field is non-empty
                    val personalityParts = mutableListOf<String>()
                    if (personality.about.isNotBlank()) personalityParts += "About: ${personality.about}"
                    if (personality.traits.isNotEmpty()) personalityParts += "Traits: ${personality.traits.joinToString(", ")}"
                    if (personality.quirks.isNotEmpty()) personalityParts += "Quirks: ${personality.quirks.joinToString(", ")}"
                    if (personality.likes.isNotEmpty()) personalityParts += "Likes: ${personality.likes.joinToString(", ")}"
                    if (personality.dislikes.isNotEmpty()) personalityParts += "Dislikes: ${personality.dislikes.joinToString(", ")}"




                    if (personalityParts.isNotEmpty()) {
                        appendLine(personalityParts.joinToString(" | "))
                    }

                    val restrictions = mutableListOf<String>()
                    if (!personality.effectiveCanTalk) {
                        restrictions += "Cannot talk (Must remain silent; do NOT generate speech or spoken dialogue for this Pokémon)"
                    }
                    if (!personality.effectiveCanAct) {
                        restrictions += "Cannot execute actions (Action commands # disabled for this Pokémon)"
                    }
                    if (!personality.effectiveCanUpdatePersonality) {
                        restrictions += "Cannot alter personality (Personality/traits/quirks are locked)"
                    }
                    if (restrictions.isNotEmpty()) {
                        appendLine("Restrictions: ${restrictions.joinToString(" | ")}")
                    }

                    // A personality slot is free — only when enableTraits is on
                    if (config.enableTraits && p.uuid == genCandidateUuid && personality.effectiveCanUpdatePersonality) {
                        val maxTraits = 2
                        val maxQuirks = 2
                        val freeTraits = personality.traits.size < maxTraits
                        val freeQuirks = personality.quirks.size < maxQuirks
                        if (freeTraits || freeQuirks) {
                            appendLine("IMPORTANT: A personality slot is free. You may discover/generate a new long-term trait or quirk for $displayName.")
                            appendLine("Rules:")
                            val formats = mutableListOf<String>()
                            if (freeTraits) formats += "&TRAIT:$displayName:<new trait>"
                            if (freeQuirks) formats += "&QUIRK:$displayName:<new quirk>"
                            appendLine("- Format: Output at the end of your response: ${formats.joinToString(" or ")}")
                            appendLine("- Must be a single word or short phrase (maximum 2-3 words, e.g. 'Energetic', 'Loves berries'). Never write full sentences.")
                            appendLine("- Consider the Pokémon's Nature (${p.effectiveNature.name.path}), but also allow unique individual characteristics.")
                            appendLine("- Do not duplicate or use traits/quirks very similar to existing ones.")
                            appendLine()
                        }
                    }

                    // Karma
                    val speciesName = p.species.name
                    val playerUUID = player.stringUUID
                    if (playerUUID != null) {
                        val karmaRoot = CobblebrainWorldSave.data.getAsJsonObject("karma")
                        if (karmaRoot.has(playerUUID)) {
                            val playerKarma = karmaRoot.getAsJsonObject(playerUUID)
                            if (playerKarma.has(speciesName)) {
                                val karmaValue = playerKarma.get(speciesName).asInt
                                appendLine("Karma: $karmaValue")
                            }
                        }
                        val killRoot = CobblebrainWorldSave.data.getAsJsonObject("kill_count")
                        if (killRoot.has(player.stringUUID)) {
                            val playerKills = killRoot.getAsJsonObject(player.stringUUID)
                            playerKills.entrySet().forEach { entry ->
                                val species = entry.key
                                val killValue = entry.value.asInt
                                appendLine("The player killed x$killValue $species")
                            }
                            killRoot.add(player.stringUUID, JsonObject())
                            CobblebrainWorldSave.save()
                        }
                    }
                }
            }
            appendLine()

            appendPasturePokemonPromptSection(this, player, selectedPastureEntities)

            appendLine("[NEARBY POKEMON]")
            if (context.nearbyPokemon.takeIfUseful() != null) {
                appendLine(context.nearbyPokemon)
            } else {
                appendLine("No nearby wild Pokémon are present, so none will participate in the dialogue. Any wild Pokémon from previous interactions have left or despawned. Only active party or pasture Pokémon listed above may speak or participate. Do NOT generate dialogue, lines, or responses for any wild Pokémon.")
            }
            appendLine()

            if (context.nearbyOtherPlayerPokemon.takeIfUseful() != null) {
                appendLine("[OTHER TRAINERS' POKEMON]")
                appendLine("(Informational context only — these Pokémon belong to other trainers and are controlled separately. Do NOT generate dialogue, speech, or # actions for them; your Pokémon may only observe or comment on them:)")
                appendLine(context.nearbyOtherPlayerPokemon)
                appendLine()
            }

            val trulyWildEntities = context.nearbyPokemonEntities.filter {
                isTrulyWildPokemonEntity(it) && !CobblebrainWorldSave.isWildGiverBusy(it)
            }
            if (config.wildPokemonTalkChance > 0.0
                && Random.nextDouble() <= config.wildPokemonTalkChance
                && trulyWildEntities.isNotEmpty()
            ) {
                val wildEntity = trulyWildEntities.randomOrNull()
                if (wildEntity != null) {
                    val giver = wildEntity.pokemon
                    val activeQuestsList = CobblebrainWorldSave.getActiveQuests(player)
                    val hasActiveQuest = activeQuestsList.any { it.get("status").asString == "IN_PROGRESS" }
                    if (!hasActiveQuest && !OfflinePlayers.isOffline(player.uuid) && Random.nextDouble() <= config.wildQuestChance) {
                        val roll = Random.nextInt(4)
                        when (roll) {
                            0 -> {
                                CobblebrainWorldSave.createAdviceQuest(player, wildEntity)
                                val secondaryQuests = CobblebrainWorldSave.getSecondaryQuests(player)
                                val adviceQuest = secondaryQuests.last()
                                val issue = adviceQuest.get("issue")?.asString ?: "something"
                                val name = giver.nickname?.string ?: giver.species.resourceIdentifier.path
                                appendLine("IMPORTANT: $name has started an ADVICE quest about $issue! It wants to talk with the player or their Pokémon team about this specific topic!")
                                player.sendSystemMessage(Component.translatable("cobblebrain.quest.started.advice", name, issue).withStyle(ChatFormatting.YELLOW))
                            }
                            1 -> {
                                CobblebrainWorldSave.createItemQuest(player, wildEntity)
                                val secondaryQuests = CobblebrainWorldSave.getSecondaryQuests(player)
                                val itemQuest = secondaryQuests.last()
                                val targetItem = itemQuest.get("target").asString
                                val amount = itemQuest.get("amount").asInt
                                val name = giver.nickname?.string ?: giver.species.resourceIdentifier.path
                                appendLine("IMPORTANT: $name has started an ITEM quest! It needs the player or their Pokémon team to gather x$amount $targetItem! It wants to talk with the player or their Pokémon team!")
                                player.sendSystemMessage(Component.translatable("cobblebrain.quest.started.item", name).withStyle(ChatFormatting.YELLOW))
                            }
                            2 -> {
                                CobblebrainWorldSave.createBattleQuest(player, wildEntity)
                                val secondaryQuests = CobblebrainWorldSave.getSecondaryQuests(player)
                                val battleQuest = secondaryQuests.last()
                                val targetSpecies = battleQuest.get("targetSpecies").asString
                                val name = giver.nickname?.string ?: giver.species.resourceIdentifier.path
                                appendLine("IMPORTANT: $name has started a BATTLE quest! It wants the player or their Pokémon team to defeat a $targetSpecies in a pokemon battle! It wants to talk with the player or their Pokémon team!")
                                player.sendSystemMessage(Component.translatable("cobblebrain.quest.started.battle", name).withStyle(ChatFormatting.YELLOW))
                            }
                            3 -> {
                                CobblebrainWorldSave.createTreasureQuest(player, wildEntity)
                                val name = giver.nickname?.string ?: giver.species.resourceIdentifier.path
                                appendLine("IMPORTANT: $name has lost its item storage, found a hidden stash, or heard rumors of items hidden by another Pokémon! It wants the player to find the barrel containing these items!")
                                player.sendSystemMessage(Component.translatable("cobblebrain.quest.started.treasure", name).withStyle(ChatFormatting.YELLOW))
                            }
                        }
                    } else if (!hasActiveQuest) {
                        appendLine("IMPORTANT: Wild Nearby pokemons (not on the team) are talking about something!")
                    }
                }
                appendLine()
            }

            appendLine("[UNAVAILABLE POKEMON]")
            val allPartyPokemon = PokemonQuery.getAllPokemon(player)
            val unavailableCount = allPartyPokemon.count {
                (it.uuid !in activeUuids && !PokemonQuery.isShoulderMounted(player, it)) || PokemonQuery.isPokemonSleeping(it) || it.currentHealth <= 0
            }
            if (unavailableCount == 0) {
                appendLine("none")
            } else {
                allPartyPokemon.forEach { p ->
                    if (p.uuid in activeUuids || (PokemonQuery.isShoulderMounted(player, p) && p.currentHealth > 0 && !PokemonQuery.isPokemonSleeping(p))) {
                        return@forEach
                    }
                    val name = p.nickname?.string ?: p.species.name
                    if (PokemonQuery.isPokemonSleeping(p)) {
                        appendLine("$name is SLEEPING, unable to talk or interact.")
                        return@forEach
                    }
                    when {
                        p.currentHealth <= 0 -> {
                            appendLine("$name is FAINTED, unable to talk or interact.")
                        }
                        else -> {
                            appendLine("$name is STORED, unable to talk or interact.")
                        }
                    }
                }
            }
            appendLine()

            if (recommendedTopics == null) {
                appendLine("[WORLD CONTEXT]")
                if (config.outputWorldContext) {
                    val worldParts = mutableListOf<String>()
                    worldParts += compactId(context.biome)
                    context.weather.let { worldParts += it }
                    context.dimension.let { worldParts += it }
                    context.timeLabel.let { worldParts += it }
                    appendLine("World: ${worldParts.joinToString(" | ")}")
                    if (!config.lowTokenMode) {
                        appendLine("Ground: ${compactId(context.blockUnder)}")
                    }
                    val sensoryPrompt = context.sensoryData.toPromptString(config.lowTokenMode)
                    if (sensoryPrompt.isNotBlank()) {
                        appendLine(sensoryPrompt)
                    }
                }

                if (!config.lowTokenMode && config.outputWorldContext) {
                    context.specialBlocks.takeIfUseful()?.let {
                        appendLine("Special blocks: $it")
                    }
                }

                if (!config.lowTokenMode && config.outputMobsContext) {
                    context.nearbyMobs.takeIfUseful()?.let {
                        appendLine("Nearby mobs: $it")
                    }
                }

                if (!config.lowTokenMode && config.outputWorldContext) {
                    context.nearbyItems.takeIfUseful()?.let { items ->
                        appendLine("Ground items: $items")



                    }
                }

                if (config.outputWorldContext) {
                    val playerParts = mutableListOf<String>()
                    playerParts += "HP ${context.health}/${context.maxHealth}"
                    context.mainHand.takeIfUseful()?.let {
                        playerParts += "Main hand: ${compactId(it)}"
                    }
                    findLookedAtPokemonName(
                        player,
                        activePokemon,
                        context.nearbyPokemonEntities + selectedPastureEntities + context.nearbyOtherPlayerPokemonEntities,
                        reversePokemonAliasMap[player.uuid] ?: emptyMap()
                    )?.let {
                        playerParts += "Looking at: $it"
                    }
                    val playerStates = mutableListOf<String>()
                    when {
                        player.isUnderWater -> playerStates += "underwater"
                        player.isInWater -> playerStates += "in water"
                    }
                    if (player.isInLava) playerStates += "in lava"
                    if (player.isOnFire) playerStates += "on fire"
                    if (playerStates.isNotEmpty()) {
                        playerParts += "State: ${playerStates.joinToString(", ")}"
                    }
                    val playerEffects = player.activeEffects
                        .mapNotNull { it.effect.unwrapKey().map { key -> key.location().path }.orElse(null) }
                        .distinct()
                        .take(4)
                    if (playerEffects.isNotEmpty()) {
                        playerParts += "Effects: ${playerEffects.joinToString(", ")}"
                    }
                    appendLine("Player: ${playerParts.joinToString(" | ")}")
                }
                appendLine()
            }

            if (config.outputFriendship && (config.increaseFriendship || config.decreaseFriendship)) {
                appendLine("[FRIENDSHIP]")
                appendLine("plus=${config.increaseFriendship}")
                appendLine("minus=${config.decreaseFriendship}")
                val rangeDesc = when {
                    config.increaseFriendship && config.decreaseFriendship -> "between -5 and +5"
                    config.increaseFriendship -> "between +1 and +5 (negative delta is DISABLED: only positive or 0)"
                    else -> "between -5 and -1 (positive delta is DISABLED: only negative or 0)"
                }
                appendLine("Format: %<PokemonName>:<delta> (Where <delta> is an integer $rangeDesc) (Only output if the interaction was meaningful)")
                appendLine()
            }

            if (config.enableTraits && !config.optimizedMode) {
                val needInit = activePokemon.filter { p ->
                    val displayName = p.nickname?.string?.takeIf { it.isNotBlank() } ?: p.species.name
                    val personality = MemorySystem.loadPersonality(p.uuid.toString(), displayName)
                    personality.effectiveCanUpdatePersonality && personality.traits.isEmpty() && personality.quirks.isEmpty()
                }
                if (needInit.isNotEmpty()) {
                    appendLine()
                    appendLine()
                    appendLine("IMPORTANT:")
                    appendLine()
                    appendLine("The following party Pokémon have no established traits or quirks:")
                    appendLine()

                    needInit.forEach { p ->
                        val displayName =
                            reversePokemonAliasMap[player.uuid]?.get(p.uuid)
                                ?: p.nickname?.string?.takeIf { it.isNotBlank() }
                                ?: p.species.name

                        appendLine("- $displayName")
                    }

                    appendLine()
                    appendLine("Generate exactly:")
                    appendLine("- 1 Trait per Pokémon")
                    appendLine("- 1 Quirk per Pokémon")
                    appendLine()
                    appendLine("Rules:")
                    appendLine("- Traits and quirks must be a single word or short phrase (maximum 2-3 words, e.g. 'Adventurous' or 'Loves berries'). Never generate full sentences or explanations.")
                    appendLine("- Traits and quirks are part of identity, not the entire personality.")
                    appendLine("- Prefer preferences, fears, habits, opinions, reactions, or recurring behaviors.")
                    appendLine("- Quirks must be discoverable through dialogue and interactions.")
                    appendLine("- NEVER use visual-only, sound-only, animation-only, or body-language quirks.")
                    appendLine("- NEVER generate a trait or quirk that already exists for that Pokémon.")
                    appendLine()
                    appendLine("Format:")
                    appendLine("&TRAIT:<PokemonName>:<trait>")
                    appendLine("&QUIRK:<PokemonName>:<quirk>")
                }
            }
        }.trim()
    }

    private fun isPromptArtifact(line: String): Boolean {
        return DialogueFilter.isPromptArtifact(line)
    }

    fun checkIaResponse(server: MinecraftServer, player: ServerPlayer, content: String) {
        val sanitized = DialogueFilter.sanitizeRawResponse(content)
        val isError = DialogueFilter.isErrorResponse(sanitized)
        val isNoPokemon = DialogueFilter.isNoPokemonHeard(sanitized)
        val last = lastResponseContent[player.uuid]

        if (sanitized.isBlank()) return
        if (!isError && !isNoPokemon && sanitized == last) return

        // Clear quest waiting states when response arrives
        isWaitingForQuestResponse[player.uuid] = false
        pendingInterruption[player.uuid] = false

        // Intercept if response is NO POK HEARD (no Pokémon heard the player)
        if (isNoPokemon) {
            lastResponseContent[player.uuid] = content
            player.sendSystemMessage(
                Component.literal("* ")
                    .append(Component.translatable("cobblebrain.dialogue.no_pokemon_heard"))
                    .append(" *")
                    .withStyle(ChatFormatting.GRAY, ChatFormatting.ITALIC)
            )
            return
        }

        // Intercept if response is an API / network error
        if (isError) {
            lastResponseContent[player.uuid] = content
            sanitized.lines().filter { it.isNotBlank() }.forEach { line ->
                val cleanLine = DialogueFilter.stripListPrefix(line).trim()
                player.sendSystemMessage(Component.literal(cleanLine).withStyle(ChatFormatting.RED))
            }
            return
        }

        // Intercept if response is session summary
        if (sanitized.startsWith("[SUMMARY_RESPONSE]")) {
            val summary = sanitized.replace("[SUMMARY_RESPONSE]", "").trim()
            
            // If generation error occurs, notify player and do not save
            if (summary.startsWith("Failed", ignoreCase = true) || summary.startsWith("Error", ignoreCase = true)) {
                player.sendSystemMessage(Component.translatable("cobblebrain.summary.error").withStyle(ChatFormatting.RED)
                    .append(Component.literal(summary).withStyle(ChatFormatting.GRAY)))
                return
            }

            CobblebrainWorldSave.setSessionSummary(player.uuid.toString(), summary)
            player.sendSystemMessage(Component.translatable("cobblebrain.summary.saved").withStyle(ChatFormatting.GREEN))
            return
        }

        // Extract and strip Stage 1 routing flags
        val parsedFlags = mutableSetOf<String>()
        DialogueFilter.FLAG_REGEX.findAll(sanitized).forEach { matchResult ->
            val tokens = matchResult.groupValues[1]
                .split(",", " ")
                .map { it.trim().uppercase() }
                .filter { it.isNotBlank() }
            parsedFlags.addAll(tokens)
        }
        val contentWithoutFlags = sanitized.replace(DialogueFilter.FLAG_REGEX, "").trim().trimEnd('|', ' ', '\t', '\r', '\n')

        var cleanedContent = contentWithoutFlags
        if (!config.optimizedMode) {
            // In legacy mode, strip background tags from speech directly
            cleanedContent = cleanedContent
                .replace(DialogueFilter.MEMORY_REGEX, "")
                .replace(DialogueFilter.TRAIT_REGEX, "")
                .replace(DialogueFilter.QUIRK_REGEX, "")
                .replace(DialogueFilter.LIKE_REGEX, "")
                .replace(DialogueFilter.DISLIKE_REGEX, "")
        }

        val allLines = cleanedContent.split(Regex("[|\n]"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { line -> DialogueFilter.stripListPrefix(line).replace(DialogueFilter.HEADER_CLEANUP_REGEX, "").trim() }
            .filter { it.isNotEmpty() }

        // Resilient Action Parser: Extract all action commands via ACTION_TAG_REGEX
        // whether separated by pipe, space, newline, or embedded within speech
        val commandLines = mutableListOf<String>()
        DialogueFilter.ACTION_TAG_REGEX.findAll(cleanedContent).forEach { match ->
            val poke = match.groupValues[1].trim()
            val act = match.groupValues[2].trim()
            val actionTarget = match.groupValues.getOrNull(3)?.trim()?.takeIf { it.isNotEmpty() }
            if (!poke.equals("SCORE", ignoreCase = true)) {
                commandLines.add(if (actionTarget != null) "#$poke:$act:$actionTarget" else "#$poke:$act")
            }
        }
        val distinctCommandLines = commandLines.distinct()

        // Clean speech of action and score tags, removing leading whitespace and normalizing punctuation
        val falas = allLines.map { line ->
            DialogueFilter.cleanSpeechText(line)
        }.filterNot {
            if (DialogueFilter.isErrorResponse(it)) return@filterNot false
            it.isBlank() ||
            DialogueFilter.isPromptArtifact(it) ||
            DialogueFilter.isSystemNarrationHallucination(it) ||
            it.startsWith("---") ||
            it.startsWith("@") ||
            it.startsWith("#") ||
            it.startsWith("&") ||
            it.startsWith("=") ||
            it.startsWith("!") ||
            it.startsWith("[FLAG", ignoreCase = true) ||
            it.startsWith("%") ||
            it.startsWith("friendship", ignoreCase = true) ||
            (it.contains(":") && DialogueFilter.isReservedSystemKeyword(it.substringBefore(":"))) ||
            !it.contains(":")
        }

        if (content.contains("~MUSIC:", ignoreCase = true) || content.contains("-V:", ignoreCase = true)) {
            println("[CobbleBrain Music] Foreground received music chunk for ${player.name.string}")
            MusicManager.handleMusicResponse(server, player, content)
        }

        // 1. Immediate Execution of In-Game Actions (# tags)
        if (config.outputActions) {
            val context = collectWorldContext(player)
            val activePokemons = PokemonQuery.findActivePokemon(player)
            distinctCommandLines.forEach { line ->
                val cmd = parseCommand(line)
                if (cmd != null && config.actionSettings.isActionActiveForAI(cmd.action)) {
                    val level = player.level() as? ServerLevel
                    val aliases = pokemonAliasMap[player.uuid] ?: emptyMap()
                    val targetUuid = aliases[cmd.pokemonName] ?: aliases.entries.firstOrNull { it.key.equals(cmd.pokemonName, ignoreCase = true) }?.value

                    val (species, uuid4) = if (cmd.pokemonName.contains("_")) {
                        Pair(cmd.pokemonName.substringBefore("_"), cmd.pokemonName.substringAfter("_").takeIf { it.isNotBlank() })
                    } else {
                        Pair(cmd.pokemonName, null)
                    }

                    val pokemon: Mob? = (if (targetUuid != null) {
                        activePokemons.firstOrNull { it.uuid == targetUuid }?.entity as? Mob
                            ?: context.nearbyPokemonEntities.firstOrNull { it.pokemon.uuid == targetUuid || it.uuid == targetUuid }
                            ?: level?.getEntity(targetUuid) as? Mob
                    } else null) ?: run {
                        // 1. Primary lookup: context.nearbyPokemonEntities by uuid4
                        if (uuid4 != null) {
                            context.nearbyPokemonEntities.firstOrNull { entity ->
                                entity.uuid.toString().substring(0, 4).equals(uuid4, ignoreCase = true) ||
                                entity.pokemon.uuid.toString().substring(0, 4).equals(uuid4, ignoreCase = true)
                            }
                        } else null
                    } ?: run {
                        // 2. Primary lookup: context.nearbyPokemonEntities by species / nickname
                        context.nearbyPokemonEntities.firstOrNull { entity ->
                            entity.pokemon.species.name.equals(species, ignoreCase = true) ||
                            entity.pokemon.species.resourceIdentifier.path.equals(species, ignoreCase = true) ||
                            entity.pokemon.nickname?.string?.equals(species, ignoreCase = true) == true
                        }
                    } ?: run {
                        // 3. Lookup in active team Pokemon
                        activePokemons.firstOrNull { p ->
                            p.species.name.equals(species, ignoreCase = true) ||
                            p.species.resourceIdentifier.path.equals(species, ignoreCase = true) ||
                            p.nickname?.string?.equals(species, ignoreCase = true) == true
                        }?.entity as? Mob
                    } ?: level?.getEntitiesOfClass(PokemonEntity::class.java, player.boundingBox.inflate(64.0)) { pokeEntity ->
                        val entityU4 = pokeEntity.uuid.toString().substring(0, 4)
                        val pokeU4 = pokeEntity.pokemon.uuid.toString().substring(0, 4)
                        (uuid4 != null && (entityU4.equals(uuid4, ignoreCase = true) || pokeU4.equals(uuid4, ignoreCase = true))) ||
                        (uuid4 == null && (
                            pokeEntity.pokemon.species.name.equals(species, ignoreCase = true) ||
                            pokeEntity.pokemon.species.resourceIdentifier.path.equals(species, ignoreCase = true) ||
                            pokeEntity.pokemon.nickname?.string?.equals(species, ignoreCase = true) == true
                        ))
                    }?.firstOrNull() ?: level?.getEntitiesOfClass(Mob::class.java, player.boundingBox.inflate(64.0)) {
                        val cleanCmdName = cleanSpeakerDisplayName(cmd.pokemonName)
                        it.displayName?.string?.equals(cmd.pokemonName, ignoreCase = true) == true ||
                        it.displayName?.string?.equals(cleanCmdName, ignoreCase = true) == true ||
                        it.displayName?.string?.equals(species, ignoreCase = true) == true
                    }?.firstOrNull()

                    val pokeObj = (pokemon as? PokemonEntity)?.pokemon ?: run {
                        if (targetUuid != null) {
                            PokemonQuery.getAllPokemon(player).firstOrNull { it.uuid == targetUuid }
                        } else null
                    }
                    if (pokeObj != null) {
                        val pokeDisplayName = pokeObj.nickname?.string?.takeIf { it.isNotBlank() } ?: pokeObj.species.name
                        val personality = MemorySystem.loadPersonality(pokeObj.uuid.toString(), pokeDisplayName)
                        if (!personality.effectiveCanAct) {
                            return@forEach
                        }
                    }

                    if (pokemon != null) {
                        // Block all # actions for Pokémon tethered to a Pasture Block or owned by another player
                        if (pokemon is PokemonEntity) {
                            if (isPasturedPokemonEntity(pokemon)) {
                                return@forEach
                            }
                            val ownerUuid = pokemon.pokemon.getOwnerUUID()
                            if (ownerUuid != null && ownerUuid != player.uuid) {
                                return@forEach
                            }
                            if (ownerUuid == null && cmd.action != "hostile" && cmd.action != "idle") {
                                return@forEach
                            }
                        }
                        if (cmd.action == "hostile" && config.wildPokemonCanBeHostile) {
                            if (pokemon !is PokemonEntity || !isTrulyWildPokemonEntity(pokemon)) {
                                return@forEach
                            }
                            val resolvedTarget: LivingEntity = if (!cmd.target.isNullOrBlank()) {
                                val targetStr = cmd.target.trim()
                                val ownerPreferred = PlayerNicknameManager.get(player.uuid, player.name.string)

                                // 1. Direct match with interacting player (IGN, scoreboard name, prompt nickname, or generic keywords)
                                if (player.name.string.equals(targetStr, ignoreCase = true) ||
                                    player.scoreboardName.equals(targetStr, ignoreCase = true) ||
                                    ownerPreferred.equals(targetStr, ignoreCase = true) ||
                                    targetStr.equals("player", ignoreCase = true) ||
                                    targetStr.equals("owner", ignoreCase = true) ||
                                    targetStr.equals("trainer", ignoreCase = true) ||
                                    targetStr.equals("me", ignoreCase = true)
                                ) {
                                    player
                                } else {
                                    // 2. Lookup among all online players by IGN, scoreboard name, or PlayerNicknameManager
                                    val foundPlayer = server.playerList.getPlayerByName(targetStr)
                                        ?: server.playerList.players.firstOrNull {
                                            it.name.string.equals(targetStr, ignoreCase = true) ||
                                            it.scoreboardName.equals(targetStr, ignoreCase = true) ||
                                            PlayerNicknameManager.get(it.uuid, it.name.string).equals(targetStr, ignoreCase = true)
                                        }

                                    if (foundPlayer != null && foundPlayer.isAlive) {
                                        foundPlayer
                                    } else {
                                        // 3. Lookup in nearby entities (other Pokemon, mobs)
                                        val (targetSpecies, targetU4) = if (targetStr.contains("_")) {
                                            Pair(targetStr.substringBefore("_"), targetStr.substringAfter("_").takeIf { it.isNotBlank() })
                                        } else {
                                            Pair(targetStr, null)
                                        }

                                        val foundEntity = context.nearbyPokemonEntities.firstOrNull { e ->
                                            val eU4 = e.uuid.toString().substring(0, 4)
                                            val pU4 = e.pokemon.uuid.toString().substring(0, 4)
                                            e.isAlive && e != pokemon && (
                                                (targetU4 != null && (eU4.equals(targetU4, ignoreCase = true) || pU4.equals(targetU4, ignoreCase = true))) ||
                                                e.pokemon.species.name.equals(targetSpecies, ignoreCase = true) ||
                                                e.pokemon.species.resourceIdentifier.path.equals(targetSpecies, ignoreCase = true) ||
                                                e.pokemon.nickname?.string?.equals(targetSpecies, ignoreCase = true) == true
                                            )
                                        } ?: level?.getEntitiesOfClass(LivingEntity::class.java, player.boundingBox.inflate(32.0)) { e ->
                                            e.isAlive && e != pokemon && (
                                                e.name.string.equals(targetStr, ignoreCase = true) ||
                                                (e as? PokemonEntity)?.let { pe ->
                                                    val sName = pe.pokemon.species.name
                                                    val sPath = pe.pokemon.species.resourceIdentifier.path
                                                    val nName = pe.pokemon.nickname?.string
                                                    val u4 = pe.uuid.toString().substring(0, 4)
                                                    sName.equals(targetSpecies, ignoreCase = true) ||
                                                    sPath.equals(targetSpecies, ignoreCase = true) ||
                                                    "${sPath}_$u4".equals(targetStr, ignoreCase = true) ||
                                                    "${sName}_$u4".equals(targetStr, ignoreCase = true) ||
                                                    (nName != null && ("${nName}_$u4".equals(targetStr, ignoreCase = true) || nName.equals(targetStr, ignoreCase = true)))
                                                } == true
                                            )
                                        }?.minByOrNull { it.distanceTo(pokemon) }

                                        // 4. Guaranteed fallback: interacting player (NEVER abort or return null!)
                                        foundEntity ?: player
                                    }
                                }
                            } else {
                                player
                            }

                            val pokeDisplayName = (pokemon as? PokemonEntity)?.pokemon?.let { it.nickname?.string ?: it.species.name }
                                ?: cleanSpeakerDisplayName(cmd.pokemonName)
                            val targetDisplayName = (resolvedTarget as? ServerPlayer)?.name?.string
                                ?: (resolvedTarget as? PokemonEntity)?.pokemon?.let { it.nickname?.string ?: it.species.name }
                                ?: resolvedTarget.name.string

                            val wasPhysicallyAttacked = CommandState.wasPhysicallyAttackedBy(pokemon, resolvedTarget) ||
                                                       CommandState.wasPhysicallyAttackedBy(pokemon, player)

                            if (wasPhysicallyAttacked) {
                                CommandState.clearPokemonIrritation(pokemon.uuid)
                                CommandState.activeTargets[pokemon.uuid] = resolvedTarget.uuid
                                CommandState.activeCommands[pokemon.uuid] = "hostile"
                                RecentEventsSystem.commandSources[pokemon.uuid] = RecentEventsSystem.CommandSource.AI

                                val hostileMsg = Component.translatable("cobblebrain.feedback.pokemon_hostile", pokeDisplayName, targetDisplayName).withStyle(ChatFormatting.RED)
                                player.sendSystemMessage(hostileMsg)
                                if (resolvedTarget is ServerPlayer && resolvedTarget != player) {
                                    resolvedTarget.sendSystemMessage(hostileMsg)
                                }
                            } else if (CommandState.isWildIrritated(pokemon.uuid)) {
                                CommandState.clearPokemonIrritation(pokemon.uuid)
                                CommandState.activeTargets[pokemon.uuid] = resolvedTarget.uuid
                                CommandState.activeCommands[pokemon.uuid] = "hostile"
                                RecentEventsSystem.commandSources[pokemon.uuid] = RecentEventsSystem.CommandSource.AI

                                val hostileMsg = Component.translatable("cobblebrain.feedback.pokemon_hostile", pokeDisplayName, targetDisplayName).withStyle(ChatFormatting.RED)
                                player.sendSystemMessage(hostileMsg)
                                if (resolvedTarget is ServerPlayer && resolvedTarget != player) {
                                    resolvedTarget.sendSystemMessage(hostileMsg)
                                }
                            } else {
                                CommandState.setPokemonIrritated(pokemon.uuid)

                                val irritatedMsg = Component.translatable("cobblebrain.feedback.pokemon_irritated", pokeDisplayName).withStyle(ChatFormatting.YELLOW)
                                player.sendSystemMessage(irritatedMsg)
                                if (resolvedTarget is ServerPlayer && resolvedTarget != player) {
                                    resolvedTarget.sendSystemMessage(irritatedMsg)
                                }
                            }
                        } else {
                            if ((cmd.action == "rest" || cmd.action == "sit") &&
                                vito.cobblebrain.sensors.isBattleBlockingRest(player.uuid, pokemon)
                            ) {
                                return@forEach
                            }
                            if (cmd.action == "idle") {
                                CommandState.clearPokemonIrritation(pokemon.uuid)
                            }
                            RecentEventsSystem.commandSources[pokemon.uuid] = RecentEventsSystem.CommandSource.AI
                            CommandState.activeCommands[pokemon.uuid] = cmd.action
                            if (cmd.action == "song") { MusicManager.startSongAction(pokemon, player)



                            }
                        }
                    }
                }
            }
        }

        // Consume temporary feedback after valid response
        temporaryFeedback[player.uuid]?.let { feedbacks ->
            feedbacks.forEach { it.remainingUses-- }
            feedbacks.removeIf { it.remainingUses <= 0 }
            if (feedbacks.isEmpty()) {
                temporaryFeedback.remove(player.uuid)
            }
        }

        lastResponseContent[player.uuid] = content
        val startTick = server.tickCount.toLong()

        // 2. Immediate Dialogue Box & Sound Delivery
        val novasMensagens = mutableListOf<ScheduledMessage>()
        val activePokemons = PokemonQuery.findActivePokemon(player)
        val activeUuidSet = activePokemons.map { it.uuid }.toSet()
        val worldContext = collectWorldContext(player)
        val nearbyWildEntities = worldContext.nearbyPokemonEntities
        val nearbyPastureEntities = worldContext.nearbyPastureEntities
        val pastureUuidSet = nearbyPastureEntities.map { it.pokemon.uuid }.toSet()
        val spokenPasturePokemon = mutableListOf<Pokemon>()
        val sharedCtx = activeSharedDialogues.remove(player.uuid)?.takeIf {
            (startTick - it.createdTick) < 2400L && isSharedMultiplayerDialogueActive(player)
        }
        val sharedOtherUuidSet = sharedCtx?.includedPokemonByOwner?.values?.flatten()?.map { it.uuid }?.toSet() ?: emptySet()
        val sharedOtherEntities = if (sharedOtherUuidSet.isNotEmpty()) {
            worldContext.nearbyOtherPlayerPokemonEntities.filter { it.pokemon.uuid in sharedOtherUuidSet }
        } else {
            emptyList()
        }
        val sharedRecipients = sharedCtx?.listenerUuids?.toList() ?: emptyList()
        val speakerLookupWildAndShared = nearbyWildEntities + sharedOtherEntities
        var speechLineIndex = -1

        // Pre-resolve speakers to detect when 2+ distinct Pokémon with the same display name speak in this reply
        val resolvedSpeakers = falas.map { line ->
            val rawSpeakerName = line.substringBefore(":").trim()
            val speaker = extractSpeakerPokemon(player, rawSpeakerName, activePokemons, speakerLookupWildAndShared, nearbyPastureEntities)
            val cleanName = cleanSpeakerDisplayName(rawSpeakerName)
            Triple(rawSpeakerName, cleanName, speaker)
        }
        val duplicateSpeakerBaseNames = resolvedSpeakers
            .mapNotNull { (_, cleanName, speaker) -> speaker?.let { cleanName.lowercase() to it.uuid } }
            .groupBy({ it.first }, { it.second })
            .filterValues { it.toSet().size > 1 }
            .keys

        falas.forEachIndexed { i, line ->
            val (rawSpeakerName, cleanSpeakerName, speaker) = resolvedSpeakers[i]
            val messageBody = if (line.contains(":")) line.substringAfter(":", "").trim() else ""

            val isPastureSpeaker = speaker != null && speaker.uuid in pastureUuidSet
            val isSharedOtherSpeaker = speaker != null && speaker.uuid in sharedOtherUuidSet
            val needsUuidSuffix = speaker != null &&
                speaker.uuid !in activeUuidSet &&
                cleanSpeakerName.lowercase() in duplicateSpeakerBaseNames
            val displaySpeakerName = if (needsUuidSuffix && speaker != null) {
                val matchedWild = if (!isPastureSpeaker && !isSharedOtherSpeaker) {
                    nearbyWildEntities.firstOrNull { it.pokemon == speaker || it.pokemon.uuid == speaker.uuid }
                } else null
                val uuid4 = (if (isPastureSpeaker || isSharedOtherSpeaker) speaker.uuid else (matchedWild?.uuid ?: speaker.uuid))
                    .toString().substring(0, 4)
                "$cleanSpeakerName ($uuid4)"
            } else {
                cleanSpeakerName
            }
            val cosmeticLine = if (line.contains(":")) "$displaySpeakerName: $messageBody" else line

            speechLineIndex = allLines.indexOfFirst { raw ->
                val cleanRaw = DialogueFilter.cleanSpeechText(raw)
                cleanRaw == line || raw.contains(line) || line.contains(raw.substringBefore("#").trim())
            }
            val originalLine = if (speechLineIndex != -1) allLines[speechLineIndex] else line
            val targetName = DialogueFilter.extractTarget(originalLine)
            val targetLivingEntity = resolveTargetEntity(
                player,
                targetName,
                activePokemons,
                nearbyWildEntities + worldContext.nearbyOtherPlayerPokemonEntities,
                nearbyPastureEntities
            )

            if (isPastureSpeaker && speaker != null) {
                markPastureParticipant(player.uuid, speaker.uuid, startTick)
                if (spokenPasturePokemon.none { it.uuid == speaker.uuid }) {
                    spokenPasturePokemon.add(speaker)
                }
            }
            if (speaker != null && speaker.getOwnerUUID() == null) {
                val wildEntity = nearbyWildEntities.firstOrNull { it.pokemon == speaker || it.pokemon.uuid == speaker.uuid }
                if (wildEntity != null) {
                    activateWildAttention(wildEntity, player, startTick, targetLivingEntity)
                }
            }
            if (speaker != null) {
                val speakerDisplayName = speaker.nickname?.string?.takeIf { it.isNotBlank() } ?: speaker.species.name
                if (!MemorySystem.loadPersonality(speaker.uuid.toString(), speakerDisplayName).effectiveCanTalk) {
                    println("[CobbleBrain] Speech skipped for active $speakerDisplayName: effectiveCanTalk is false")
                    return@forEachIndexed
                }
            } else {
                val aliases = pokemonAliasMap[player.uuid] ?: emptyMap()
                val targetUuid = aliases[rawSpeakerName] ?: aliases.entries.firstOrNull { it.key.equals(rawSpeakerName, ignoreCase = true) }?.value
                val party = PokemonQuery.getAllPokemon(player)
                val targetPoke = if (targetUuid != null) {
                    party.firstOrNull { it.uuid == targetUuid }
                } else {
                    party.firstOrNull {
                        it.species.name.equals(rawSpeakerName, ignoreCase = true) ||
                        it.nickname?.string?.equals(rawSpeakerName, ignoreCase = true) == true
                    }
                }
                if (targetPoke != null) {
                    val pokeDisplayName = targetPoke.nickname?.string?.takeIf { it.isNotBlank() } ?: targetPoke.species.name
                    if (!MemorySystem.loadPersonality(targetPoke.uuid.toString(), pokeDisplayName).effectiveCanTalk) {
                        println("[CobbleBrain] Speech skipped for party $pokeDisplayName: effectiveCanTalk is false")
                        return@forEachIndexed
                    }
                }
            }

            var mod = 0f
            speechLineIndex = allLines.indexOfFirst { raw ->
                val cleanRaw = DialogueFilter.cleanSpeechText(raw)
                cleanRaw == line || raw.contains(line) || line.contains(raw.substringBefore("#").trim())
            }
            if (speechLineIndex != -1 && speechLineIndex + 1 < allLines.size) {
                val nextLine = allLines[speechLineIndex + 1]
                var match = Regex("""friendship\s+([\w\s.'♀♂-]+):\s*([\d.,]+)\s*([+-])\s*(-?\d+)""", RegexOption.IGNORE_CASE).find(nextLine)
                var isNewFormat = false
                if (match == null) {
                    match = Regex("""%\s*([\w\s.'♀♂-]+)\s*:\s*([+-])\s*(\d+)""", RegexOption.IGNORE_CASE).find(nextLine)
                    isNewFormat = true
                }
                if (match != null) {
                    val friendshipTargetName = match.groupValues[1].trim()
                    if (friendshipTargetName.equals(rawSpeakerName, ignoreCase = true) || friendshipTargetName.equals(cleanSpeakerName, ignoreCase = true)) {
                        val sinal = if (isNewFormat) match.groupValues[2] else match.groupValues[3]
                        val valor = (if (isNewFormat) match.groupValues[3] else match.groupValues[4]).toFloat()
                        mod = (if (sinal == "-") -valor else valor) * 0.03f
                        mod = mod.coerceIn(-0.18f, 0.18f)
                    }
                }
            }

            novasMensagens.add(ScheduledMessage(
                player = player,
                text = cosmeticLine,
                sendAtTick = if (i == 0) startTick else startTick + (i * 100),
                speaker = speaker,
                pitchMod = mod,
                targetName = targetName,
                preserveDisplayName = needsUuidSuffix,
                sharedRecipients = sharedRecipients
            ))
        }

        // Replace any previous dialogue with this new set
        scheduledMessages[player.uuid] = novasMensagens.toMutableList()
        if (novasMensagens.isNotEmpty()) {
            advanceRecentMemoryTurn(player.uuid)
        }

        // Process &START_QUEST tag if generated in foreground
        if (contentWithoutFlags.contains("&START_QUEST", ignoreCase = true)) {
            processStartQuestTag(server, player, contentWithoutFlags)
        }

        // 3. Pipeline Branching: Optimized Mode vs Legacy Flow
        if (config.optimizedMode) {
            val isHighMemory = config.outputMemories.equals("HIGH", ignoreCase = true)
            val hasActiveAdviceQuest = config.outputQuests && CobblebrainWorldSave.getActiveQuests(player).any {
                it.get("type")?.takeIf { t -> t.isJsonPrimitive }?.asString == "ADVICE" &&
                    it.get("status")?.takeIf { s -> s.isJsonPrimitive }?.asString == "IN_PROGRESS"
            }
            val effectiveFlags = if (hasActiveAdviceQuest) parsedFlags + "QUEST" else parsedFlags
            val hasRelevantFlags = effectiveFlags.any { it in setOf("FRIENDSHIP", "QUEST", "MEMORY", "TRAIT", "QUIRK", "CATCH") }

            val stage2Participants = (activePokemons + spokenPasturePokemon).distinctBy { it.uuid }
            val needsInitialAbout = config.enableRecap && stage2Participants.any { p ->
                val displayName = p.nickname?.string?.takeIf { it.isNotBlank() } ?: p.species.name
                val personality = MemorySystem.loadPersonality(p.uuid.toString(), displayName)
                personality.effectiveCanUpdatePersonality && personality.effectiveAllowAiEditAbout && personality.about.isBlank()
            }
            val recapCount = if (config.enableRecap) (messagesSinceLastRecap[player.uuid] ?: 0) + 1 else 0
            if (config.enableRecap) {
                messagesSinceLastRecap[player.uuid] = recapCount
            }
            val shouldRunRecap = config.enableRecap && ("RECAP" in effectiveFlags || recapCount >= 5 || needsInitialAbout)

            if (shouldRunRecap || isHighMemory || hasRelevantFlags) {
                if (shouldRunRecap) {
                    messagesSinceLastRecap[player.uuid] = 0
                }
                val playerMsg = lastPlayerMessage[player.uuid] ?: ""

                val bgPrompt = buildBackgroundResolutionPrompt(
                    player,
                    stage2Participants,
                    playerMsg,
                    contentWithoutFlags,
                    effectiveFlags,
                    includeRecap = shouldRunRecap
                )

                if (bgPrompt.isNotBlank()) {
                    vito.cobblebrain.engine.StoryDebugger.recordLog(
                        storyId = "system",
                        blockId = "stage1_foreground",
                        blockType = vito.cobblebrain.model.NodeType.DIALOGUE,
                        status = vito.cobblebrain.engine.NodeExecutionStatus.SUCCESS,
                        level = "INFO",
                        message = "Stage 1 Foreground completed. Triggering asynchronous Stage 2 background state resolution (flags=$effectiveFlags, recap=$shouldRunRecap).",
                        server = server
                    )

                    sendToPlayerBackground?.invoke(player, bgPrompt)
                }
            }

            // Experimental Shared Multiplayer Dialogue: trigger parallel Stage 2 on each participating listener
            // so each listener's own client evaluates friendship/memories/traits/recap ONLY for their own Pokémon.
            if (sharedCtx != null && isSharedMultiplayerDialogueActive(player)) {
                val speakerPreferred = PlayerNicknameManager.get(player.uuid, player.name.string)
                val speakerPlayerMsg = lastPlayerMessage[player.uuid] ?: ""
                val listenerFlags = effectiveFlags.filter { it in setOf("FRIENDSHIP", "MEMORY", "TRAIT", "QUIRK", "RECAP") }.toSet()
                val listenerHasRelevantFlags = listenerFlags.any { it in setOf("FRIENDSHIP", "MEMORY", "TRAIT", "QUIRK") }

                sharedCtx.includedPokemonByOwner.forEach { (listenerUuid, listenerPokemon) ->
                    val listenerPlayer = server.playerList.getPlayer(listenerUuid) ?: return@forEach
                    if (!listenerPlayer.isAlive ||
                        listenerPlayer.isRemoved ||
                        !listenerPlayer.connection.isAcceptingMessages ||
                        OfflinePlayers.isOffline(listenerUuid)
                    ) {
                        return@forEach
                    }

                    val listenerNeedsInitialAbout = config.enableRecap && listenerPokemon.any { p ->
                        val dName = p.nickname?.string?.takeIf { it.isNotBlank() } ?: p.species.name
                        val personality = MemorySystem.loadPersonality(p.uuid.toString(), dName)
                        personality.effectiveCanUpdatePersonality && personality.effectiveAllowAiEditAbout && personality.about.isBlank()
                    }
                    val listenerRecapCount = if (config.enableRecap) (messagesSinceLastRecap[listenerUuid] ?: 0) + 1 else 0
                    if (config.enableRecap) {
                        messagesSinceLastRecap[listenerUuid] = listenerRecapCount
                    }
                    val listenerShouldRunRecap = config.enableRecap && ("RECAP" in listenerFlags || listenerRecapCount >= 5 || listenerNeedsInitialAbout)

                    if (listenerShouldRunRecap || isHighMemory || listenerHasRelevantFlags) {
                        if (listenerShouldRunRecap) {
                            messagesSinceLastRecap[listenerUuid] = 0
                        }
                        // Ensure listener's alias maps contain the exact names used in Stage 1 for their Pokémon
                        val lAliases = pokemonAliasMap.getOrPut(listenerUuid) { mutableMapOf() }
                        val lReverse = reversePokemonAliasMap.getOrPut(listenerUuid) { mutableMapOf() }
                        listenerPokemon.forEach { p ->
                            val usedAlias = sharedCtx.aliasesByPokemonUuid[p.uuid]
                                ?: p.nickname?.string?.takeIf { it.isNotBlank() }
                                ?: p.species.name
                            lAliases[usedAlias] = p.uuid
                            lReverse[p.uuid] = usedAlias
                        }

                        val listenerMsgContext = "[Shared multiplayer conversation initiated by $speakerPreferred — evaluate ONLY ${listenerPlayer.name.string}'s own Pokémon below]: $speakerPlayerMsg"
                        val listenerBgPrompt = buildBackgroundResolutionPrompt(
                            listenerPlayer,
                            listenerPokemon,
                            listenerMsgContext,
                            contentWithoutFlags,
                            listenerFlags,
                            includeRecap = listenerShouldRunRecap
                        )
                        if (listenerBgPrompt.isNotBlank()) {
                            sendToPlayerBackground?.invoke(listenerPlayer, listenerBgPrompt)
                        }
                    }
                }
            }
        } else {
            // Legacy flow: apply background state updates synchronously from the monolithic response
            applyBackgroundStateUpdates(server, player, contentWithoutFlags, isCall2 = false)
        }
    }

    /**
     * Handles Stage 2 background state resolution safely on the main server thread.
     * Contains a Disconnect Guard to prevent NullPointerExceptions if the player disconnects during the async call.
     */
    fun checkBackgroundResponse(server: MinecraftServer, player: ServerPlayer, content: String) {
        server.execute {
            // Disconnect Guard: check if player is removed or no longer connected
            if (player.isRemoved || !player.connection.isAcceptingMessages) {
                vito.cobblebrain.engine.StoryDebugger.recordLog(
                    storyId = "system",
                    blockId = "stage2_background",
                    blockType = vito.cobblebrain.model.NodeType.DIALOGUE,
                    status = vito.cobblebrain.engine.NodeExecutionStatus.FALLBACK_TRIGGERED,
                    level = "WARN",
                    message = "Background state resolution cancelled: Player is no longer connected.",
                    server = server
                )
                return@execute
            }

            if (content.isBlank() || content.startsWith("Error", ignoreCase = true) || content.startsWith("!Error", ignoreCase = true) || content.startsWith("Background state evaluation error", ignoreCase = true)) {
                vito.cobblebrain.engine.StoryDebugger.recordLog(
                    storyId = "system",
                    blockId = "stage2_background",
                    blockType = vito.cobblebrain.model.NodeType.DIALOGUE,
                    status = vito.cobblebrain.engine.NodeExecutionStatus.FALLBACK_TRIGGERED,
                    level = "WARN",
                    message = "Stage 2 background state evaluation returned error/empty: $content",
                    server = server
                )
                return@execute
            }

    
            try {
                if (content.contains("~MUSIC:", ignoreCase = true) || content.contains("-V:", ignoreCase = true) ||
                    content.contains("[SONG_INFO]", ignoreCase = true) || content.contains("[TIMELINE]", ignoreCase = true) ||
                    content.contains("[DRUM_PATTERNS]", ignoreCase = true)
                ) {
                    println("[CobbleBrain Music] Background received music chunk for ${player.name.string}")
                    MusicManager.handleMusicResponse(server, player, content)
                    return@execute
                }
            applyBackgroundStateUpdates(server, player, content, isCall2 = true)
                vito.cobblebrain.engine.StoryDebugger.recordLog(
                    storyId = "system",
                    blockId = "stage2_background",
                    blockType = vito.cobblebrain.model.NodeType.DIALOGUE,
                    status = vito.cobblebrain.engine.NodeExecutionStatus.SUCCESS,
                    level = "INFO",
                    message = "Stage 2 background state resolution applied successfully.",
                    server = server
                )
            } catch (e: Throwable) {
                vito.cobblebrain.engine.StoryDebugger.recordLog(
                    storyId = "system",
                    blockId = "stage2_background",
                    blockType = vito.cobblebrain.model.NodeType.DIALOGUE,
                    status = vito.cobblebrain.engine.NodeExecutionStatus.FAILED,
                    level = "ERROR",
                    message = "Exception in background state resolution: ${e.message}",
                    details = e.stackTraceToString(),
                    server = server
                )
            }
        }
    }

    fun processStartQuestTag(server: MinecraftServer, player: ServerPlayer, text: String) {
        if (!config.outputQuests) return
        val match = DialogueFilter.START_QUEST_REGEX.find(text) ?: return

        val activeQuests = CobblebrainWorldSave.getActiveQuests(player)
        val hasActiveQuest = activeQuests.any { it.get("status")?.asString == "IN_PROGRESS" }
        if (hasActiveQuest) return

        val rawPokeName = match.groupValues[1].trim()
        val rawType = match.groupValues[2].trim().uppercase()
        val extraArg = match.groupValues.getOrNull(3)?.trim()?.takeIf { it.isNotEmpty() }

        val level = player.serverLevel()
        val worldCtx = collectWorldContext(player)
        val nearbyWild = worldCtx.nearbyPokemonEntities.filter {
            isTrulyWildPokemonEntity(it) && !CobblebrainWorldSave.isWildGiverBusy(it)
        }

        val targetUuid = pokemonAliasMap[player.uuid]?.get(rawPokeName)
        val cleanName = rawPokeName.substringBefore("#").substringBefore("_").trim()

        val giverEntity: PokemonEntity? = nearbyWild.firstOrNull { entity ->
            (targetUuid != null && (entity.uuid == targetUuid || entity.pokemon.uuid == targetUuid)) ||
            entity.pokemon.species.name.equals(cleanName, ignoreCase = true) ||
            entity.pokemon.species.resourceIdentifier.path.equals(cleanName, ignoreCase = true) ||
            entity.pokemon.nickname?.string?.equals(cleanName, ignoreCase = true) == true ||
            entity.displayName?.string?.contains(cleanName, ignoreCase = true) == true
        }

        if (giverEntity == null) {
            println("[CobbleBrain Quests] Could not start quest: no matching wild Pokémon nearby for '$rawPokeName'.")
            return
        }

        val giverName = giverEntity.pokemon.nickname?.string?.takeIf { it.isNotBlank() } ?: giverEntity.pokemon.species.name

        when (rawType) {
            "ITEM" -> {
                CobblebrainWorldSave.createItemQuest(player, giverEntity)
                if (extraArg != null) {
                    val q = CobblebrainWorldSave.getActiveQuests(player).lastOrNull()
                    if (q != null && extraArg.isNotBlank()) {
                        q.addProperty("target", extraArg.lowercase().replace(" ", "_"))
                        CobblebrainWorldSave.save()
                    }
                }
                player.sendSystemMessage(
                    Component.translatable("cobblebrain.quest.started.item", giverName)
                        .withStyle(ChatFormatting.YELLOW)
                )
            }
            "BATTLE" -> {
                CobblebrainWorldSave.createBattleQuest(
                    player,
                    giverEntity,
                    requestedSpecies = extraArg?.takeIf { it.isNotBlank() }
                )
                player.sendSystemMessage(
                    Component.translatable("cobblebrain.quest.started.battle", giverName)
                        .withStyle(ChatFormatting.YELLOW)
                )
            }
            "TREASURE" -> {
                CobblebrainWorldSave.createTreasureQuest(player, giverEntity)
                player.sendSystemMessage(
                    Component.translatable("cobblebrain.quest.started.treasure", giverName)
                        .withStyle(ChatFormatting.YELLOW)
                )
            }
            "ADVICE" -> {
                CobblebrainWorldSave.createAdviceQuest(player, giverEntity)
                val q = CobblebrainWorldSave.getActiveQuests(player).lastOrNull()
                if (extraArg != null && q != null) {
                    q.addProperty("issue", extraArg)
                    q.addProperty("questSummary", "Wants advice about $extraArg")
                    CobblebrainWorldSave.save()
                }
                val issue = q?.get("issue")?.asString ?: extraArg ?: "personal problem"
                player.sendSystemMessage(
                    Component.translatable("cobblebrain.quest.started.advice", giverName, issue)
                        .withStyle(ChatFormatting.YELLOW)
                )
            }
            else -> {
                println("[CobbleBrain Quests] Unknown quest type: $rawType")
            }
        }

        vito.cobblebrain.engine.StoryDebugger.recordLog(
            storyId = "system",
            blockId = "start_quest_tag",
            blockType = vito.cobblebrain.model.NodeType.DIALOGUE,
            status = vito.cobblebrain.engine.NodeExecutionStatus.SUCCESS,
            level = "INFO",
            message = "Quest started via &START_QUEST: Type=$rawType, Giver=$giverName",
            server = server
        )
    }

    private fun applyBackgroundStateUpdates(server: MinecraftServer, player: ServerPlayer, content: String, isCall2: Boolean) {
        val sanitized = DialogueFilter.sanitizeRawResponse(content)
        val memoryRegex = DialogueFilter.MEMORY_REGEX
        val replaceTraitRegex = DialogueFilter.REPLACE_TRAIT_REGEX
        val replaceQuirkRegex = DialogueFilter.REPLACE_QUIRK_REGEX
        val traitRegex = DialogueFilter.TRAIT_REGEX
        val quirkRegex = DialogueFilter.QUIRK_REGEX

        val newlyIdentified = mutableSetOf<String>()
        val playerNotified = notifiedPersonalityThisSession.getOrPut(player.uuid) { ConcurrentHashMap.newKeySet() }
        val alreadyNotifiedPriorToThis = playerNotified.toSet()
        val notifiedThisInteraction = mutableSetOf<UUID>()

        fun canNotifyThisSession(uuid: UUID): Boolean {
            return uuid !in alreadyNotifiedPriorToThis
        }

        data class TargetPokemonResult(
            val uuid: UUID,
            val cleanDisplayName: String,
            val pokemon: Pokemon? = null
        )

        fun resolveTargetPokemon(name: String): TargetPokemonResult? {
            val raw = name.trim()
            if (raw.isBlank()) return null
            val baseName = raw.substringBefore("#").trim()
            val speciesPrefix = if (baseName.contains("_") && baseName.substringAfterLast("_").length == 4) {
                baseName.substringBeforeLast("_")
            } else {
                baseName
            }

            val aliases = pokemonAliasMap[player.uuid] ?: emptyMap()
            val targetUuid = aliases[raw]
                ?: aliases.entries.firstOrNull { it.key.equals(raw, ignoreCase = true) }?.value
                ?: aliases[baseName]
                ?: aliases.entries.firstOrNull { it.key.substringBefore("#").equals(baseName, ignoreCase = true) }?.value
                ?: aliases[speciesPrefix]
                ?: aliases.entries.firstOrNull { it.key.substringBefore("_").equals(speciesPrefix, ignoreCase = true) }?.value

            val party = PokemonQuery.getAllPokemon(player)
            val matchedParty = (if (targetUuid != null) {
                party.firstOrNull { it.uuid == targetUuid }
            } else null) ?: party.firstOrNull { p ->
                p.nickname?.string?.equals(raw, ignoreCase = true) == true ||
                p.nickname?.string?.equals(baseName, ignoreCase = true) == true ||
                p.species.name.equals(raw, ignoreCase = true) ||
                p.species.name.equals(baseName, ignoreCase = true) ||
                p.species.name.equals(speciesPrefix, ignoreCase = true) ||
                p.species.resourceIdentifier.path.equals(speciesPrefix, ignoreCase = true)
            }

            if (matchedParty != null) {
                val cleanDisplay = matchedParty.nickname?.string?.takeIf { it.isNotBlank() } ?: matchedParty.species.name
                return TargetPokemonResult(matchedParty.uuid, cleanDisplay, matchedParty)
            }

            val bgWorldCtx = collectWorldContext(player)
            val nearbyPasture = bgWorldCtx.nearbyPastureEntities
            val matchedPasture = (if (targetUuid != null) {
                nearbyPasture.firstOrNull { it.pokemon.uuid == targetUuid || it.uuid == targetUuid }
            } else null) ?: nearbyPasture.firstOrNull { e ->
                val p = e.pokemon
                p.nickname?.string?.equals(raw, ignoreCase = true) == true ||
                p.nickname?.string?.equals(baseName, ignoreCase = true) == true ||
                p.species.name.equals(raw, ignoreCase = true) ||
                p.species.name.equals(baseName, ignoreCase = true) ||
                p.species.name.equals(speciesPrefix, ignoreCase = true) ||
                p.species.resourceIdentifier.path.equals(speciesPrefix, ignoreCase = true)
            }

            if (matchedPasture != null) {
                val p = matchedPasture.pokemon
                val cleanDisplay = p.nickname?.string?.takeIf { it.isNotBlank() } ?: p.species.name
                return TargetPokemonResult(p.uuid, cleanDisplay, p)
            }

            val nearbyWild = bgWorldCtx.nearbyPokemonEntities.filter { isTrulyWildPokemonEntity(it) }
            val matchedWild = (if (targetUuid != null) {
                nearbyWild.firstOrNull { it.pokemon.uuid == targetUuid || it.uuid == targetUuid }
            } else null) ?: nearbyWild.firstOrNull { e ->
                val p = e.pokemon
                p.nickname?.string?.equals(raw, ignoreCase = true) == true ||
                p.nickname?.string?.equals(baseName, ignoreCase = true) == true ||
                p.species.name.equals(raw, ignoreCase = true) ||
                p.species.name.equals(baseName, ignoreCase = true) ||
                p.species.name.equals(speciesPrefix, ignoreCase = true) ||
                p.species.resourceIdentifier.path.equals(speciesPrefix, ignoreCase = true)
            }

            if (matchedWild != null) {
                val p = matchedWild.pokemon
                val cleanDisplay = p.nickname?.string?.takeIf { it.isNotBlank() } ?: p.species.name
                return TargetPokemonResult(p.uuid, cleanDisplay, p)
            }

            if (targetUuid != null) {
                return TargetPokemonResult(targetUuid, speciesPrefix)
            }

            return null
        }

        fun resolvePokemonUuid(name: String): UUID? = resolveTargetPokemon(name)?.uuid

        // 1. Process Replace Traits (&REPLACE_TRAIT:<PokemonName>:<OldTrait>-><NewTrait>)
        replaceTraitRegex.findAll(sanitized).forEach { match ->
            if (!config.enableTraits) return@forEach
            val rawPokeName = match.groupValues[1].trim()
            val rawOld = match.groupValues[2].trim()
            val rawNew = match.groupValues[3].trim()

            val target = resolveTargetPokemon(rawPokeName)
            if (target != null && rawNew.isNotBlank()) {
                val uuid = target.uuid
                val displayName = target.cleanDisplayName
                val personality = MemorySystem.loadPersonality(uuid.toString(), displayName)
                if (!personality.effectiveCanUpdatePersonality) return@forEach
                val oldIndex = personality.traits.indexOfFirst {
                    it.equals(rawOld, ignoreCase = true) ||
                    it.contains(rawOld, ignoreCase = true) ||
                    rawOld.contains(it, ignoreCase = true)
                }
                if (oldIndex != -1) {
                    val previous = personality.traits[oldIndex]
                    if (personality.effectiveLockedTraits.any { it.equals(previous, ignoreCase = true) }) return@forEach
                    personality.traits[oldIndex] = rawNew
                    MemorySystem.savePersonality(uuid.toString(), personality, displayName)
                    vito.cobblebrain.engine.StoryDebugger.recordLog(
                        storyId = "system",
                        blockId = "stage2_background",
                        blockType = vito.cobblebrain.model.NodeType.DIALOGUE,
                        status = vito.cobblebrain.engine.NodeExecutionStatus.SUCCESS,
                        level = "INFO",
                        message = "[Trait Evolved] $displayName: $previous -> $rawNew",
                        server = server
                    )
                    if (!config.hidePersonalityCreation && canNotifyThisSession(uuid) && uuid !in notifiedThisInteraction) {
                        player.sendSystemMessage(
                            Component.translatable("cobblebrain.personality.evolved", displayName)
                                .withStyle(ChatFormatting.GOLD)
                        )
                        player.sendSystemMessage(
                            Component.translatable("cobblebrain.personality.editor_hint")
                                .withStyle(ChatFormatting.GRAY, ChatFormatting.ITALIC)
                        )
                        notifiedThisInteraction.add(uuid)
                    }
                } else if (personality.traits.size < 2) {
                    personality.traits.add(rawNew)
                    MemorySystem.savePersonality(uuid.toString(), personality, displayName)
                    if (canNotifyThisSession(uuid) && uuid !in notifiedThisInteraction) {
                        newlyIdentified.add(displayName)
                        notifiedThisInteraction.add(uuid)
                    }
                }
            }
        }

        // 2. Process Replace Quirks (&REPLACE_QUIRK:<PokemonName>:<OldQuirk>-><NewQuirk>)
        replaceQuirkRegex.findAll(sanitized).forEach { match ->
            if (!config.enableTraits) return@forEach
            val rawPokeName = match.groupValues[1].trim()
            val rawOld = match.groupValues[2].trim()
            val rawNew = match.groupValues[3].trim()

            val target = resolveTargetPokemon(rawPokeName)
            if (target != null && rawNew.isNotBlank()) {
                val uuid = target.uuid
                val displayName = target.cleanDisplayName
                val personality = MemorySystem.loadPersonality(uuid.toString(), displayName)
                if (!personality.effectiveCanUpdatePersonality) return@forEach
                val oldIndex = personality.quirks.indexOfFirst {
                    it.equals(rawOld, ignoreCase = true) ||
                    it.contains(rawOld, ignoreCase = true) ||
                    rawOld.contains(it, ignoreCase = true)
                }
                if (oldIndex != -1) {
                    val previous = personality.quirks[oldIndex]
                    if (personality.effectiveLockedQuirks.any { it.equals(previous, ignoreCase = true) }) return@forEach
                    personality.quirks[oldIndex] = rawNew
                    MemorySystem.savePersonality(uuid.toString(), personality, displayName)
                    vito.cobblebrain.engine.StoryDebugger.recordLog(
                        storyId = "system",
                        blockId = "stage2_background",
                        blockType = vito.cobblebrain.model.NodeType.DIALOGUE,
                        status = vito.cobblebrain.engine.NodeExecutionStatus.SUCCESS,
                        level = "INFO",
                        message = "[Quirk Evolved] $displayName: $previous -> $rawNew",
                        server = server
                    )
                    if (!config.hidePersonalityCreation && canNotifyThisSession(uuid) && uuid !in notifiedThisInteraction) {
                        player.sendSystemMessage(
                            Component.translatable("cobblebrain.personality.evolved", displayName)
                                .withStyle(ChatFormatting.GOLD)
                        )
                        player.sendSystemMessage(
                            Component.translatable("cobblebrain.personality.editor_hint")
                                .withStyle(ChatFormatting.GRAY, ChatFormatting.ITALIC)
                        )
                        notifiedThisInteraction.add(uuid)
                    }
                } else if (personality.quirks.size < 2) {
                    personality.quirks.add(rawNew)
                    MemorySystem.savePersonality(uuid.toString(), personality, displayName)
                    if (canNotifyThisSession(uuid) && uuid !in notifiedThisInteraction) {
                        newlyIdentified.add(displayName)
                        notifiedThisInteraction.add(uuid)
                    }
                }
            }
        }

        // 3. Process New Traits (&TRAIT:<PokemonName>:<trait>) with Semicolon Fail-Safe
        fun applySingleTrait(targetName: String, traitText: String) {
            val cleanTrait = DialogueFilter.stripListPrefix(traitText).trim()
            if (cleanTrait.isBlank()) return
            val target = resolveTargetPokemon(targetName) ?: return
            val uuid = target.uuid
            val displayName = target.cleanDisplayName
            val personality = MemorySystem.loadPersonality(uuid.toString(), displayName)
            if (!personality.effectiveCanUpdatePersonality) return
            if (personality.traits.size < 2) {
                val isDup = personality.traits.any { existing ->
                    existing.equals(cleanTrait, ignoreCase = true) ||
                    existing.lowercase().contains(cleanTrait.lowercase()) ||
                    cleanTrait.lowercase().contains(existing.lowercase())
                }
                if (!isDup) {
                    personality.traits.add(cleanTrait)
                    MemorySystem.savePersonality(uuid.toString(), personality, displayName)
                    if (canNotifyThisSession(uuid) && uuid !in notifiedThisInteraction) {
                        newlyIdentified.add(displayName)
                        notifiedThisInteraction.add(uuid)
                    }
                }
            }
        }

        traitRegex.findAll(sanitized).forEach { match ->
            if (!config.enableTraits) return@forEach
            val pokemonName = match.groupValues[1].trim()
            val fullValue = match.groupValues[2].trim()

            if (fullValue.contains(";")) {
                val parts = fullValue.split(";").map { it.trim() }.filter { it.isNotBlank() }
                parts.forEach { part ->
                    if (part.contains(":") && !part.startsWith("&")) {
                        val subName = part.substringBefore(":").trim()
                        val subTrait = part.substringAfter(":").trim()
                        applySingleTrait(subName, subTrait)
                    } else {
                        applySingleTrait(pokemonName, part.removePrefix("&TRAIT:").removePrefix("&trait:").trim())
                    }
                }
            } else {
                applySingleTrait(pokemonName, fullValue)
            }
        }

        // 4. Process New Quirks (&QUIRK:<PokemonName>:<quirk>) with Semicolon Fail-Safe
        fun applySingleQuirk(targetName: String, quirkText: String) {
            val cleanQuirk = DialogueFilter.stripListPrefix(quirkText).trim()
            if (cleanQuirk.isBlank()) return
            val target = resolveTargetPokemon(targetName) ?: return
            val uuid = target.uuid
            val displayName = target.cleanDisplayName
            val personality = MemorySystem.loadPersonality(uuid.toString(), displayName)
            if (!personality.effectiveCanUpdatePersonality) return
            if (personality.quirks.size < 2) {
                val isDup = personality.quirks.any { existing ->
                    existing.equals(cleanQuirk, ignoreCase = true) ||
                    existing.lowercase().contains(cleanQuirk.lowercase()) ||
                    cleanQuirk.lowercase().contains(existing.lowercase())
                }
                if (!isDup) {
                    personality.quirks.add(cleanQuirk)
                    MemorySystem.savePersonality(uuid.toString(), personality, displayName)
                    if (canNotifyThisSession(uuid) && uuid !in notifiedThisInteraction) {
                        newlyIdentified.add(displayName)
                        notifiedThisInteraction.add(uuid)
                    }
                }
            }
        }

        quirkRegex.findAll(sanitized).forEach { match ->
            if (!config.enableTraits) return@forEach
            val pokemonName = match.groupValues[1].trim()
            val fullValue = match.groupValues[2].trim()

            if (fullValue.contains(";")) {
                val parts = fullValue.split(";").map { it.trim() }.filter { it.isNotBlank() }
                parts.forEach { part ->
                    if (part.contains(":") && !part.startsWith("&")) {
                        val subName = part.substringBefore(":").trim()
                        val subQuirk = part.substringAfter(":").trim()
                        applySingleQuirk(subName, subQuirk)
                    } else {
                        applySingleQuirk(pokemonName, part.removePrefix("&QUIRK:").removePrefix("&quirk:").trim())
                    }
                }
            } else {
                applySingleQuirk(pokemonName, fullValue)
            }
        }

        // 4b. Process Likes (&LIKE:<PokemonName>:<like>) with Semicolon Fail-Safe
        fun applySingleLike(targetName: String, likeText: String) {
            val cleanLike = DialogueFilter.stripListPrefix(likeText).trim()
            if (cleanLike.isBlank()) return
            if (config.maxAiLikes <= 0) return
            val target = resolveTargetPokemon(targetName) ?: return
            val uuid = target.uuid
            val displayName = target.cleanDisplayName
            val personality = MemorySystem.loadPersonality(uuid.toString(), displayName)
            if (!personality.effectiveCanUpdatePersonality) return
            if (personality.likes.size < config.maxAiLikes) {
                val isDup = personality.likes.any { existing ->
                    existing.equals(cleanLike, ignoreCase = true) ||
                    existing.lowercase().contains(cleanLike.lowercase()) ||
                    cleanLike.lowercase().contains(existing.lowercase())
                }
                val isLocked = personality.effectiveLockedLikes.any { it.equals(cleanLike, ignoreCase = true) }
                if (!isDup && !isLocked) {
                    personality.likes.add(cleanLike)
                    MemorySystem.savePersonality(uuid.toString(), personality, displayName)
                }
            }
        }

        DialogueFilter.LIKE_REGEX.findAll(sanitized).forEach { match ->
            if (!config.enableTraits) return@forEach
            val pokemonName = match.groupValues[1].trim()
            val fullValue = match.groupValues[2].trim()

            if (fullValue.contains(";")) {
                val parts = fullValue.split(";").map { it.trim() }.filter { it.isNotBlank() }
                parts.forEach { part ->
                    if (part.contains(":") && !part.startsWith("&")) {
                        val subName = part.substringBefore(":").trim()
                        val subLike = part.substringAfter(":").trim()
                        applySingleLike(subName, subLike)
                    } else {
                        applySingleLike(pokemonName, part.removePrefix("&LIKE:").removePrefix("&like:").trim())
                    }
                }
            } else {
                applySingleLike(pokemonName, fullValue)
            }
        }

        // 4c. Process Dislikes (&DISLIKE:<PokemonName>:<dislike>) with Semicolon Fail-Safe
        fun applySingleDislike(targetName: String, dislikeText: String) {
            val cleanDislike = DialogueFilter.stripListPrefix(dislikeText).trim()
            if (cleanDislike.isBlank()) return
            if (config.maxAiDislikes <= 0) return
            val target = resolveTargetPokemon(targetName) ?: return
            val uuid = target.uuid
            val displayName = target.cleanDisplayName
            val personality = MemorySystem.loadPersonality(uuid.toString(), displayName)
            if (!personality.effectiveCanUpdatePersonality) return
            if (personality.dislikes.size < config.maxAiDislikes) {
                val isDup = personality.dislikes.any { existing ->
                    existing.equals(cleanDislike, ignoreCase = true) ||
                    existing.lowercase().contains(cleanDislike.lowercase()) ||
                    cleanDislike.lowercase().contains(existing.lowercase())
                }
                val isLocked = personality.effectiveLockedDislikes.any { it.equals(cleanDislike, ignoreCase = true) }
                if (!isDup && !isLocked) {
                    personality.dislikes.add(cleanDislike)
                    MemorySystem.savePersonality(uuid.toString(), personality, displayName)
                }
            }
        }

        DialogueFilter.DISLIKE_REGEX.findAll(sanitized).forEach { match ->
            if (!config.enableTraits) return@forEach
            val pokemonName = match.groupValues[1].trim()
            val fullValue = match.groupValues[2].trim()

            if (fullValue.contains(";")) {
                val parts = fullValue.split(";").map { it.trim() }.filter { it.isNotBlank() }
                parts.forEach { part ->
                    if (part.contains(":") && !part.startsWith("&")) {
                        val subName = part.substringBefore(":").trim()
                        val subDislike = part.substringAfter(":").trim()
                        applySingleDislike(subName, subDislike)
                    } else {
                        applySingleDislike(pokemonName, part.removePrefix("&DISLIKE:").removePrefix("&dislike:").trim())
                    }
                }
            } else {
                applySingleDislike(pokemonName, fullValue)
            }
        }

        if (!config.hidePersonalityCreation && newlyIdentified.isNotEmpty()) {
            newlyIdentified.forEach { pokeName ->
                player.sendSystemMessage(
                    Component.translatable("cobblebrain.personality.identified", pokeName)
                        .withStyle(ChatFormatting.GOLD)
                )
            }
            player.sendSystemMessage(
                Component.translatable("cobblebrain.personality.editor_hint")
                    .withStyle(ChatFormatting.GRAY, ChatFormatting.ITALIC)
            )
        }
        playerNotified.addAll(notifiedThisInteraction)

        // 3. Process Memories
        if (!config.outputMemories.equals("OFF", ignoreCase = true)) {
            memoryRegex.findAll(sanitized).forEach { match ->
                val namesStr = match.groupValues[1].trim()
                val memoryText = match.groupValues[2].trim()
                val keywordsStr = match.groupValues.getOrNull(3)?.trim() ?: ""

                if (memoryText.isBlank()) return@forEach

                val names = namesStr.split(",").map { it.trim() }
                val targets = names.mapNotNull { resolveTargetPokemon(it) }

                if (targets.isNotEmpty()) {
                    val participantsList = targets.map { it.uuid.toString() }
                    val parsedKeywords = keywordsStr.split(",")
                        .map { it.trim().lowercase() }
                        .filter { it.isNotEmpty() }
                    val keywordsList = parsedKeywords.ifEmpty {
                        memoryText.lowercase()
                            .split(Regex("[^a-zA-Z0-9áéíóúâêîôûãõç\\-]+"))
                            .filter { it.length >= 4 }
                            .distinct()
                            .take(6)
                    }

                    val memoryObj = Memory(
                        participants = participantsList,
                        memory = memoryText,
                        keywords = keywordsList,
                        createdTick = server.tickCount.toLong(),
                        playerMessage = lastPlayerMessage[player.uuid] ?: ""
                    )

                    targets.forEach { target ->
                        MemorySystem.saveMemory(target.uuid.toString(), memoryObj, target.cleanDisplayName)
                        recordRecentMemoryKey(player.uuid, target.uuid, memoryText)
                    }
                }
            }
        }

        // 4. Process Resumes
        val allParts = content.split(Regex("[|\n]")).map { it.trim() }
        val resumeLines = allParts.filter { it.startsWith("!RESUME", ignoreCase = true) || it.startsWith("=") }
        resumeLines.forEach { line ->
            val resumeText = if (line.startsWith("!RESUME", ignoreCase = true)) {
                line.substringAfter("!RESUME").removePrefix(":").trim()
            } else {
                line.removePrefix("=").trim()
            }
            if (resumeText.isNotBlank()) {
                val list = serverLastInteractions.getOrPut(player.uuid) { mutableListOf() }
                list.add(resumeText)
                while (list.size > 15) {
                    list.removeAt(0)
                }
            }
        }

        if (config.enableRecap) {
            // 4b. Process Recap System: Story Recap (&STORY_RECAP:<summary>)
            DialogueFilter.STORY_RECAP_REGEX.findAll(sanitized).forEach { match ->
                val storyRecap = match.groupValues[1].trim()
                if (storyRecap.isNotBlank()) {
                    CobblebrainWorldSave.setSessionSummary(player.uuid.toString(), storyRecap)
                    messagesSinceLastRecap[player.uuid] = 0
                    vito.cobblebrain.engine.StoryDebugger.recordLog(
                        storyId = "system",
                        blockId = "stage2_background",
                        blockType = vito.cobblebrain.model.NodeType.DIALOGUE,
                        status = vito.cobblebrain.engine.NodeExecutionStatus.SUCCESS,
                        level = "INFO",
                        message = "[Story Recap Updated] $storyRecap",
                        server = server
                    )
                }
            }

            // 4c. Process Recap System: Character Observation (&CHAR_RECAP:<PokemonName>:<bio>)
            fun truncateAboutCleanly(rawText: String, maxChars: Int = 220): String {
                val normalized = rawText.replace(Regex("\\s+"), " ").trim().trim('"', '\'')
                if (normalized.length <= maxChars) return normalized
                val cut = normalized.substring(0, maxChars)
                val lastSentenceEnd = maxOf(cut.lastIndexOf('.'), cut.lastIndexOf('!'), cut.lastIndexOf('?'))
                if (lastSentenceEnd >= maxChars / 2) {
                    return cut.substring(0, lastSentenceEnd + 1).trim()
                }
                val lastSpace = cut.lastIndexOf(' ')
                return (if (lastSpace > 0) cut.substring(0, lastSpace) else cut).trimEnd(',', ';', ':', '-') + "."
            }

            DialogueFilter.CHAR_RECAP_REGEX.findAll(sanitized).forEach { match ->
                val pokeName = match.groupValues[1].trim()
                val charBio = truncateAboutCleanly(match.groupValues[2].trim(), 220)
                if (charBio.isNotBlank()) {
                    val target = resolveTargetPokemon(pokeName)
                    if (target != null) {
                        val uuid = target.uuid
                        val displayName = target.cleanDisplayName
                        val personality = MemorySystem.loadPersonality(uuid.toString(), displayName)
                        if (personality.effectiveCanUpdatePersonality && personality.effectiveAllowAiEditAbout) {
                            personality.about = charBio
                            MemorySystem.savePersonality(uuid.toString(), personality, displayName)
                            vito.cobblebrain.engine.StoryDebugger.recordLog(
                                storyId = "system",
                                blockId = "stage2_background",
                                blockType = vito.cobblebrain.model.NodeType.DIALOGUE,
                                status = vito.cobblebrain.engine.NodeExecutionStatus.SUCCESS,
                                level = "INFO",
                                message = "[Character Bio Observed] $displayName: $charBio",
                                server = server
                            )
                        }
                    }
                }
            }
        }

        // 5. Process Quest Summaries
        val summaryLines = allParts.filter { 
            it.startsWith("&", ignoreCase = true) && 
            !it.startsWith("&TRAIT:", ignoreCase = true) && 
            !it.startsWith("&QUIRK:", ignoreCase = true) && 
            !it.startsWith("&REPLACE_TRAIT:", ignoreCase = true) && 
            !it.startsWith("&REPLACE_QUIRK:", ignoreCase = true) && 
            !it.startsWith("&LIKE:", ignoreCase = true) &&
            !it.startsWith("&DISLIKE:", ignoreCase = true) &&
            !it.startsWith("&MEMORY:", ignoreCase = true) &&
            !it.startsWith("&STORY_RECAP:", ignoreCase = true) &&
            !it.startsWith("&CHAR_RECAP:", ignoreCase = true) &&
            !it.startsWith("&START_QUEST:", ignoreCase = true) 
        }
        summaryLines.forEach { line ->
            val summaryText = line.substringAfter("&").removePrefix(":").trim()
            if (summaryText.isNotBlank()) {
                val activeQuests = CobblebrainWorldSave.getActiveQuests(player)
                val lastQuest = activeQuests.firstOrNull { it.get("status")?.asString == "IN_PROGRESS" }
                if (lastQuest != null) {
                    lastQuest.addProperty("questSummary", summaryText)
                    CobblebrainWorldSave.save()
                }
            }
        }

        // 5b. Process Dynamic Quest Start (&START_QUEST:<PokemonName>:<TYPE>)
        processStartQuestTag(server, player, content)

        // 6. Process Guaranteed Catch (!<WildPokemonName>)
        if (config.outputGuaranteedCatch) {
            val catchMatch = DialogueFilter.CATCH_REGEX.find(sanitized)
            if (catchMatch != null) {
                val rawPokemonName = catchMatch.groupValues.getOrNull(1)?.trim().orEmpty()
                val ignoredPlaceholders = setOf("catch", "none", "null", "nothing", "false", "empty", "no", "n/a")
                if (rawPokemonName.isNotEmpty() && rawPokemonName.lowercase() !in ignoredPlaceholders) {
                    val targetUuid = resolvePokemonUuid(rawPokemonName)
                    val cleanSpeciesName = rawPokemonName.substringBefore("_").substringBefore("#").trim()

                    // Restrict strictly to wild Pokémon that actually participated in this conversation (present in dialogueAliases)
                    val dialogueAliases = pokemonAliasMap[player.uuid]?.values?.toSet() ?: emptySet()
                    val dialogueWildCandidates = if (dialogueAliases.isNotEmpty()) {
                        player.serverLevel().getEntitiesOfClass(PokemonEntity::class.java, player.boundingBox.inflate(14.0)) {
                            it.pokemon.getOwnerUUID() == null &&
                                it.isAlive &&
                                !it.isRemoved &&
                                (it.pokemon.uuid in dialogueAliases || it.uuid in dialogueAliases)
                        }
                    } else emptyList()

                    val wildPokemon = when {
                        targetUuid != null -> {
                            dialogueWildCandidates.firstOrNull {
                                it.uuid == targetUuid || it.pokemon.uuid == targetUuid
                            }
                        }
                        cleanSpeciesName.isNotEmpty() -> {
                            dialogueWildCandidates.filter {
                                it.pokemon.species.name.equals(cleanSpeciesName, ignoreCase = true) ||
                                    it.pokemon.nickname?.string?.equals(cleanSpeciesName, ignoreCase = true) == true
                            }.minByOrNull { it.distanceTo(player) }
                        }
                        else -> null
                    }

                    wildPokemon?.let { entity ->
                        CommandState.clearPokemonIrritation(entity.uuid)
                        if (CommandState.activeCommands[entity.uuid] == "hostile") {
                            CommandState.activeCommands.remove(entity.uuid)
                        }
                        CommandState.activeTargets.remove(entity.uuid)
                        vito.cobblebrain.sensors.safeClearTarget(entity)

                        val wasAlreadyGuaranteed = entity.tags.contains("cobblebrain:guaranteed_${player.uuid}")
                        entity.addTag("cobblebrain:guaranteed_${player.uuid}")
                        guaranteedCatchPokemon.add(entity.uuid)
                        markGuaranteedCatchForCapture(entity.pokemon.uuid, player.uuid)
                        val nameToDisplay = entity.pokemon.species.name
                        entity.customName = Component.literal(nameToDisplay).withStyle(ChatFormatting.GREEN, ChatFormatting.BOLD)
                        entity.isCustomNameVisible = true

                        if (!wasAlreadyGuaranteed) {
                            player.sendSystemMessage(
                                Component.translatable("cobblebrain.pokemon.convinced", nameToDisplay)
                                    .withStyle(ChatFormatting.GREEN, ChatFormatting.ITALIC)
                            )
                        }
                    }
                }
            }
        }

        // 7. Process Advice Quest Score
        handleAdviceQuestResponse(player, null, content)

        // 8. Process Friendship Updates (party + owned nearby pasture Pokémon)
        val playerPastureEntities = collectWorldContext(player).nearbyPastureEntities
        val playerPastureUuids = playerPastureEntities.map { it.pokemon.uuid }.toSet()
        val legacyFriendshipRegex = Regex("""friendship\s+([\w\s.'♀♂#-]+):\s*([\d.,]+)\s*([+-])\s*(-?\d+)""", RegexOption.IGNORE_CASE)
        val friendshipPercentRegex = Regex("""(?:^|[\s|;])%\s*([\w\s.'♀♂#-]+)\s*:\s*([+-]?\s*\d+)""", RegexOption.IGNORE_CASE)

        fun applyFriendship(nomePokemon: String, rawDelta: String) {
            if (!config.outputFriendship) return
            val cleanDelta = rawDelta.replace(" ", "")
            val rawIncremento = cleanDelta.toIntOrNull() ?: return
            val incrementoInt = rawIncremento.coerceIn(-5, 5)
            if (incrementoInt == 0) return

            val uuid = resolvePokemonUuid(nomePokemon)
            val ownedCandidates = (PokemonQuery.getAllPokemon(player) + playerPastureEntities.map { it.pokemon }).distinctBy { it.uuid }
            val matched = if (uuid != null) {
                ownedCandidates.firstOrNull { it.uuid == uuid }
            } else {
                val cleanName = nomePokemon.substringBefore("#").substringBefore("_").trim()
                ownedCandidates.firstOrNull {
                    it.nickname?.string?.equals(cleanName, ignoreCase = true) == true ||
                    it.species.name.equals(cleanName, ignoreCase = true)
                }
            }
            // For pastured Pokémon, resolve the authoritative PCStore instance so friendship persists cleanly
            val alvo = if (matched != null && matched.uuid in playerPastureUuids) {
                try {
                    Cobblemon.storage.getPC(player)[matched.uuid] ?: matched
                } catch (_: Throwable) {
                    matched
                }
            } else {
                matched
            }

            if (alvo != null) {
                var applied = false
                if (incrementoInt > 0 && config.increaseFriendship) {
                    alvo.incrementFriendship(incrementoInt)
                    applied = true
                } else if (incrementoInt < 0 && config.decreaseFriendship) {
                    alvo.decrementFriendship(-incrementoInt)
                    applied = true
                }

                if (applied) {
                    val displayName = alvo.nickname?.string?.takeIf { it.isNotBlank() } ?: alvo.species.name

                    if (config.showFriendship) {
                        val formatted = if (incrementoInt > 0) "+$incrementoInt" else "$incrementoInt"
                        player.sendSystemMessage(
                            Component.literal("Friendship $displayName: $formatted").withStyle(if (incrementoInt > 0) ChatFormatting.GREEN else ChatFormatting.RED)
                        )
                    }

                    vito.cobblebrain.engine.StoryDebugger.recordLog(
                        storyId = "system",
                        blockId = "stage2_background",
                        blockType = vito.cobblebrain.model.NodeType.DIALOGUE,
                        status = vito.cobblebrain.engine.NodeExecutionStatus.SUCCESS,
                        level = "INFO",
                        message = "[Friendship Update] $displayName: ${if (incrementoInt > 0) "+$incrementoInt" else "$incrementoInt"}",
                        server = server
                    )
                }
            }
        }

        for (match in legacyFriendshipRegex.findAll(content)) {
            val nome = match.groupValues[1]
            val sinal = match.groupValues[3]
            val valor = match.groupValues[4]
            applyFriendship(nome, "$sinal$valor")
        }
        for (match in friendshipPercentRegex.findAll(content)) {
            val nome = match.groupValues[1]
            val delta = match.groupValues[2]
            applyFriendship(nome, delta)
        }
    }

    fun triggerSessionSummary(player: ServerPlayer) {
        if (OfflinePlayers.isOffline(player.uuid)) {
            player.sendSystemMessage(Component.translatable("cobblebrain.summary.offline_unavailable").withStyle(ChatFormatting.RED))
            return
        }
        player.sendSystemMessage(Component.translatable("cobblebrain.summary.saving").withStyle(ChatFormatting.YELLOW))

        val ownActivePokemon = PokemonQuery.findActivePokemon(player)

        val contextData = buildPrompt(player, ownActivePokemon, "[SESSION SUMMARY REQUEST]")
        
        sendToPlayerSummary?.invoke(player, contextData)
    }

    var sendToPlayerSummary: ((ServerPlayer, String) -> Unit)? = null
}
