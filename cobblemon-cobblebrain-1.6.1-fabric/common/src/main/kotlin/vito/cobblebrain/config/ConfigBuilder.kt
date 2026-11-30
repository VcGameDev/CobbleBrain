package vito.cobblebrain.config

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.io.PrintWriter

class ConfigBuilder<T> private constructor(
    private val clazz: Class<T>,
    private val path: String
) {
    companion object {
        fun <T> load(clazz: Class<T>, path: String): T {
            return ConfigBuilder(clazz, path)._load()
        }
    }

    fun _load(): T {
        val gson = GsonBuilder()
            .disableHtmlEscaping()
            .setPrettyPrinting()
            .create()

        val configFile = File("config/$path.json5")
        configFile.parentFile.mkdirs()

        val defaultConfig = clazz.getDeclaredConstructor().newInstance()
        val defaultJson = JsonParser.parseString(gson.toJson(defaultConfig)).asJsonObject

        var userJson: JsonObject? = null

        if (configFile.exists()) {
            try {
                val text = configFile.readText()
                // Caution: simple regex may remove values inside strings
                val cleanText = text.replace(Regex("""^\s*//.*$""", RegexOption.MULTILINE), "")
                userJson = JsonParser.parseString(cleanText).asJsonObject
            } catch (e: Exception) {
                println("Error reading config file: ${e.message}")
            }
        }

        if (userJson == null) {
            userJson = defaultJson.deepCopy()
            writeFile(configFile, gson, userJson)
        } else {
            // Migrate renamed keys (e.g. localApiProvider -> customApiProvider)
            if (userJson.has("localApiProvider") && !userJson.has("customApiProvider")) {
                userJson.add("customApiProvider", userJson.get("localApiProvider"))
            }

            if (userJson.has("outputMemories") && userJson.get("outputMemories").isJsonPrimitive) {
                val prim = userJson.getAsJsonPrimitive("outputMemories")
                if (prim.isBoolean) {
                    userJson.addProperty("outputMemories", if (prim.asBoolean) "AVERAGE" else "OFF")
                }
            }

            var changed = false
            for ((key, value) in defaultJson.entrySet()) {
                if (!userJson.has(key)) {
                    userJson.add(key, value)
                    changed = true
                }
            }
            if (changed) {
                writeFile(configFile, gson, userJson)
            }
        }

        return gson.fromJson(userJson, clazz)
    }

    private fun writeFile(file: File, gson: Gson, json: JsonObject) {
        var commentedJson = gson.toJson(json)

        commentedJson = commentedJson.replace(
            Regex("""\[\s*([\s\S]*?)\s*]""")
        ) { match ->
            val conteudo = match.groupValues[1]
                .replace(Regex("""\s+"""), "")
            "[${conteudo}]"
        }

        val comments = mapOf(
            "\"apiKey\"" to "//========================= // AI CONFIGURATION // =========================\n\n\n// The API key used for authentication with the AI system. It can be a Bearer token or a Google API key depending on the provider.",
            "\"apiBaseUrl\"" to "\n// The base URL of the API endpoint. Examples include OpenAI, OpenRouter, Google AI Studio, Player2, or a local LM Studio server.",
            "\"useChatEndpoint\"" to "\n// Automatically appends the standard Chat Completions endpoint to the API Base URL. Disable it if your provider already includes the full endpoint.",
            "\"apiModel\"" to "\n// The names of the AI models to use. Examples are gemini-2.5-flash, gemma-3-12b-it, or gpt-4.1-mini.",
            "\"temperature\"" to "\n// Controls the randomness of responses. Lower values are more deterministic, higher values are more creative.",
            "\"aiProvider\"" to "\n// Optional provider hint for OpenRouter routing. Ignored by other providers.",
            "\"reasoningEffort\"" to "\n// Defines the reasoning effort for supported models. Options include high, medium, low, auto or none.",
            "\"requestTimeoutSeconds\"" to "\n// Maximum time to wait for an AI response before cancelling the request.",
            "\"debugLogging\"" to "\n// Enables debug logging. Logs are stored in the cobblebrain/logs folder.",
            "\"customApiProvider\"" to "\n// Tells CobbleBrain how to format requests for specific providers. Supported: player2, lmstudio.",
            "\"selectedLanguage\"" to "\n// Language used for Pokémon dialogue and AI responses.",
            "\"preferredName\"" to "\n// Preferred name Pokémon will use instead of your Minecraft username.",
            "\"offlineMode\"" to "\n// Enables Offline Mode. Pokémon responses are generated locally without internet access.",
            "\"offlineTalkMode\"" to "\n// Selects the offline dialogue generator to use.",
            "\"psychicTranslation\"" to "\n// Allows Psychic-type Pokémon to naturally speak human language and occasionally interpret other Pokémon.",
            "\"actionHudAnchor\"" to "\n// Screen anchor position for the Pokémon Action HUD (RIGHT_CENTER, RIGHT_TOP, RIGHT_BOTTOM, LEFT_CENTER, LEFT_TOP, LEFT_BOTTOM, BOTTOM_CENTER).",
            "\"actionHudOffsetX\"" to "\n// Horizontal pixel offset for the Action HUD.",
            "\"actionHudOffsetY\"" to "\n// Vertical pixel offset for the Action HUD.",
            "\"dialogueInChat\"" to "\n\n//========================= // GAME AND INTERACTIONS // =========================\n\n\n// Shows generated dialogue directly in chat.",
            "\"chatbubbles\"" to "\n// Displays dialogue above Pokémon as chat bubbles.",
            "\"forceOfflineMode\"" to "\n// Forces Offline Mode for every player on this server. Clients cannot disable it while connected.",
            "\"disableWelcomeMessage\"" to "\n// Disables the CobbleBrain welcome message shown when players join.",
            "\"pokemonTalk\"" to "\n// Enables Pokémon dialogue.",
            "\"needsPokemonTranslator\"" to "\n// Requires an Exp. Share to understand Pokémon. Otherwise they speak using creature vocalizations.",
            "\"allowPokemonPVP\"" to "\n// Allows Pokémon to battle other players' Pokémon.",
            "\"allowPokemonPVE\"" to "\n// Allows Pokémon to attack hostile mobs.",
            "\"enableKarma\"" to "\n// Enables karma gain/loss and karma-based mechanics.",
            "\"scheduleRaids\"" to "\n// Enables karma raids when your relationship with a species becomes very negative.",
            "\"lowTokenMode\"" to "\n// Sends less world information to the AI, reducing token usage and response cost.",
            "\"dialogueOnDamage\"" to "\n// Pokémon may comment when entities take damage.",
            "\"dialogueOnBattle\"" to "\n// Pokémon may speak during battles.",
            "\"spontaneousDialogueChance\"" to "\n// Chance for Pokémon to start spontaneous conversations.",
            "\"wildPokemonTalkChance\"" to "\n// Chance for nearby wild Pokémon to join an existing conversation.",
            "\"wildQuestChance\"" to "\n// Chance for a wild Pokémon to naturally start a STORY, SECONDARY or ADVICE quest.",
            "\"listenToChat\"" to "\n// Allows regular (non-command) chat messages to trigger AI responses.",
            "\"characteristics\"" to "\n// Defines custom personality notes for individual Pokémon.",
            "\"maxInteractionSaves\"" to "\n// Number of recent interaction summaries kept for conversation continuity.",
            "\"maxStoredMemories\"" to "\n// Maximum number of stored memories per Pokémon.",
            "\"maxRelevantMemories\"" to "\n// Maximum relevant memories retrieved for each prompt.",
            "\"maxFriendship\"" to "\n// Maximum friendship level achievable with Pokémon.",
            "\"decreaseFriendship\"" to "\n// Allows dialogue to decrease friendship.",
            "\"increaseFriendship\"" to "\n// Allows dialogue to increase friendship.",
            "\"showFriendship\"" to "\n// Displays friendship changes in chat.",
            "\"instruct\"" to "\n\n//========================= // PROMPT AND OUTPUT // =========================\n\n\n// Custom instructions sent to the AI before every conversation.",
            "\"playerAbout\"" to "\n// Custom description of the player/trainer sent to the AI (appearance, personality, habits, backstory).",
            "\"outputFormat\"" to "\n// Custom AI output format. Only edit if you know how CobbleBrain parses responses.",
            "\"useDefaultOutput\"" to "\n// Uses the recommended output format bundled with this version of CobbleBrain.",
            "\"keyRotation\"" to "\n// Automatically switches API keys when configured errors occur.",
            "\"modelRotation\"" to "\n// Automatically switches AI models when configured errors occur.",
            "\"keyRotationTrigger\"" to "\n// HTTP status codes that trigger API key rotation.",
            "\"modelRotationTrigger\"" to "\n// HTTP status codes that trigger model rotation.",
            "\"baseCandidateMemories\"" to "\n// Base number of candidate memories retrieved for initial search. Increases dynamically based on active party size.",
            "\"enableAiMemoryRetrieval\"" to "\n// Enables AI-driven memory retrieval for broader candidate selection.",
            "\"outputDialogue\"" to "\n// Enables dialogue generation.",
            "\"outputActions\"" to "\n// Enables AI-controlled Pokémon actions.",
            "\"outputFriendship\"" to "\n// Enables friendship changes.",
            "\"outputMemories\"" to "\n// Enables Pokémon memories.",
            "\"outputQuests\"" to "\n// Enables the quest system.",
            "\"outputWorldContext\"" to "\n// Provides the AI with information about the current environment (time, biome, weather).",
            "\"maxNotableBlocks\"" to "\n// Maximum number of notable blocks included in the world context prompt (0 = disabled, max 20).",
            "\"maxNearbyItems\"" to "\n// Maximum number of dropped ground items included in the world context prompt (0 = disabled, max 20).",
            "\"outputMobsContext\"" to "\n// Gives the AI awareness of nearby non-Pokémon entities.",
            "\"outputLastContext\"" to "\n// Sends recent interaction history to maintain conversation context.",
            "\"outputBlockSensors\"" to "\n// Provides the AI with awareness of nearby specific blocks.",
            "\"outputPokemonLanguage\"" to "\n// Makes Pokémon communicate using creature vocalizations instead of human language.",
            "\"outputGuaranteedCatch\"" to "\n// Enables the Guaranteed Catch mechanic after exceptional interactions.",
            "\"outputApril1\"" to "\n// Activates special April Fools actions. Only enable this if you want chaos!",
            "\"allowClientPersonalityEditing\"" to "\n// Allows clients to edit Pokémon personality characteristics.",
            "\"hidePersonalityCreation\"" to "\n// Hides notifications in chat when personality traits and quirks are created or evolved.",
            "\"maxAiLikes\"" to "\n// Maximum number of likes the AI can dynamically discover and add to a Pokémon through dialogue (0 to disable).",
            "\"maxAiDislikes\"" to "\n// Maximum number of dislikes the AI can dynamically discover and add to a Pokémon through dialogue (0 to disable).",
            "\"allowCustomClientPrompt\"" to "\n// Allows clients to use their own custom instruct and player description on the server.",
            "\"enableTraits\"" to "\n// Enables Pokémon personality traits and behavioral characteristics.",
            "\"enablePasturePokemonDialogue\"" to "\n// Allows nearby Pokémon tethered to your Pasture Blocks to participate in conversations (dialogue, friendship, memories, personality; actions disabled).",
            "\"experimentalSharedPokemonDialogue\"" to "\n// [EXPERIMENTAL] Allows nearby players' active Pokémon to talk together in a single shared conversation (requires Optimized Mode ON, Allow Custom Client Prompt OFF, and Allow Client Personality Editing OFF).",
            "\"wildPokemonCanBeHostile\"" to "\n// Allows wild Pokémon to use the hostile action (H) to target and attack players.",
            "\"hostileDamageMultiplier\"" to "\n// Multiplies physical damage of wild Pokémon executing H and creatures generated in Raids."
        )


        comments.forEach { (field, comment) ->
            commentedJson = commentedJson.replace(field, "$comment\n  $field")
        }

        PrintWriter(file).use { pw ->
            pw.print(commentedJson)
        }
    }
}

object ConfigHandler {
    lateinit var config: CobblebrainConfig

    fun load() {
        config = ConfigBuilder.load(CobblebrainConfig::class.java, "cobblebrain")
        config.actionSettings.migrateLegacy()
    }

    fun save() {
        val gson = GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create()
        val json = JsonParser.parseString(gson.toJson(config)).asJsonObject
        val file = File("config/cobblebrain.json5")
        vito.cobblebrain.social.DiskWriteExecutor.submit {
            try {
                PrintWriter(file).use { pw ->
                    pw.print(gson.toJson(json))
                }
            } catch (e: Exception) {
                println("Error saving cobblebrain.json5: ${e.message}")
            }
        }
    }
}

object ClientConfigHandler {
    lateinit var clientConfig: CobblebrainClientConfig

    fun isInitialized(): Boolean = ::clientConfig.isInitialized

    fun ensureCreativePrompt(list: List<String>): List<String> {
        val clean = list.filter { line ->
            val norm = line.trim().replace(" ", "").uppercase()
            line.isNotBlank() && norm != "[CREATIVEPROMPT]" && norm != "[CREATIVE_PROMPT]"
        }
        return listOf("[CREATIVEPROMPT]") + clean
    }

    fun ensurePlayerAboutHeader(list: List<String>?): List<String> {
        val base = list ?: CobblebrainClientConfig.DEFAULT_PLAYER_ABOUT
        val clean = base.filter { line ->
            val norm = line.trim().replace(" ", "").uppercase()
            line.isNotBlank() && norm != "[ABOUTTHEPLAYER]" && norm != "[ABOUT_THE_PLAYER]"
        }
        return listOf("[ABOUT THE PLAYER]") + clean
    }

    fun load() {
        val configFile = File("config/cobblebrain_client.json5")
        val existedBefore = configFile.exists()
        var hadPresetKey = false
        if (existedBefore) {
            try {
                val text = configFile.readText()
                val cleanText = text.replace(Regex("""^\s*//.*$""", RegexOption.MULTILINE), "")
                val obj = JsonParser.parseString(cleanText).asJsonObject
                hadPresetKey = obj.has("presetMode")
            } catch (e: Exception) {
            }
        }

        clientConfig = ConfigBuilder.load(CobblebrainClientConfig::class.java, "cobblebrain_client")
        clientConfig.instruct = ensureCreativePrompt(clientConfig.instruct)
        clientConfig.playerAbout = ensurePlayerAboutHeader(clientConfig.playerAbout)

        AiProfileManager.load()
        if (existedBefore && !hadPresetKey) {
            clientConfig.presetMode = "Custom"
            clientConfig.isCustomizedFromPreset = false
            save()
        }
    }

    fun save() {
        clientConfig.instruct = ensureCreativePrompt(clientConfig.instruct)
        clientConfig.playerAbout = ensurePlayerAboutHeader(clientConfig.playerAbout)
        val gson = GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create()
        val json = JsonParser.parseString(gson.toJson(clientConfig)).asJsonObject
        val file = File("config/cobblebrain_client.json5")
        vito.cobblebrain.social.DiskWriteExecutor.submit {
            try {
                PrintWriter(file).use { pw ->
                    pw.print(gson.toJson(json))
                }
            } catch (e: Exception) {
                println("Error saving cobblebrain_client.json5: ${e.message}")
            }
        }
    }
}
