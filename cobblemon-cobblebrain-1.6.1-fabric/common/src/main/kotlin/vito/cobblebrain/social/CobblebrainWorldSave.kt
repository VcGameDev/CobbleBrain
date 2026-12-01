package vito.cobblebrain.social

import com.cobblemon.mod.common.entity.pokemon.PokemonEntity
import java.io.File
import java.io.FileReader
import java.io.FileWriter
import java.util.UUID
import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import net.minecraft.ChatFormatting
import net.minecraft.core.component.DataComponents
import net.minecraft.network.chat.ClickEvent
import net.minecraft.network.chat.Component
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.server.network.Filterable
import net.minecraft.world.entity.Mob
import net.minecraft.world.level.storage.LevelResource
import net.minecraft.world.entity.ai.goal.Goal
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.item.component.WrittenBookContent
import net.minecraft.world.level.levelgen.Heightmap
import net.minecraft.world.effect.MobEffectInstance
import net.minecraft.world.effect.MobEffects
import vito.cobblebrain.config.ConfigHandler
import kotlin.random.Random

object MobBridge {
    var addGoal: ((Mob, Int, Goal) -> Unit)? = null
    var removeGoal: ((Mob, Goal) -> Unit)? = null

    var getGoals: ((Mob) -> List<Goal>)? = null
}

class FollowPlayerGoal(
    val pokemon: PokemonEntity,
    val player: ServerPlayer,
    val speed: Double,
    val startDistance: Float,
    val stopDistance: Float,
    val maxDistance: Double
) : Goal() {

    override fun canUse(): Boolean {
        return player.isAlive && !player.hasDisconnected() && pokemon.level() == player.level() && pokemon.distanceTo(player) > startDistance
    }

    override fun canContinueToUse(): Boolean {
        return player.isAlive && !player.hasDisconnected() && pokemon.isAlive && pokemon.level() == player.level() && pokemon.distanceTo(player) > stopDistance
    }

    override fun start() {
        if (vito.cobblebrain.sensors.isPokemonEntitySleeping(pokemon)) {
            vito.cobblebrain.sensors.stopRestAndSleep(pokemon.pokemon, pokemon, player.server)
        }
    }

    override fun tick() {
        if (pokemon.level() != player.level()) return
        if (pokemon.tickCount % 10 == 0 && vito.cobblebrain.sensors.isPokemonEntitySleeping(pokemon)) {
            vito.cobblebrain.sensors.stopRestAndSleep(pokemon.pokemon, pokemon, player.server)
        }
        val distance = pokemon.distanceTo(player)

        if (distance > maxDistance) {
            pokemon.teleportTo(player.x, player.y, player.z)
        } else {
            pokemon.navigation.moveTo(player, speed)
        }

        pokemon.lookAt(player, 30f, 30f)
    }
}

object CobblebrainWorldSave {
    data class Quest(
        val player: ServerPlayer,
        val type: String,
        var active: Boolean,
        val target: String? = null,
        val amount: Int? = null,
        val questSummary: String? = null,
        val storyId: String? = null
    )

    private lateinit var saveFile: File
    private val quests: MutableList<Quest> = mutableListOf()
    var data: JsonObject = JsonObject()

    fun init(server: MinecraftServer) {
        val dataDir = server.getWorldPath(LevelResource.ROOT).resolve("data").toFile()
        dataDir.mkdirs()

        saveFile = File(dataDir, "cobblebrainWorldSave.json")

        if (saveFile.exists()) {
            try {
                FileReader(saveFile).use { reader ->
                    val element = JsonParser.parseReader(reader)
                    data = if (element.isJsonObject) element.asJsonObject else JsonObject()
                }
            } catch (e: Exception) {
                println("[CobbleBrain] Warning: Could not parse cobblebrainWorldSave.json (corrupted or empty): ${e.message}")
                try {
                    val backup = File(dataDir, "cobblebrainWorldSave.json.corrupted")
                    saveFile.copyTo(backup, overwrite = true)
                } catch (_: Exception) {}
                data = JsonObject()
            }
        } else {
            data = JsonObject()
        }
        checkDataStructure()
        cleanOrphanWildData(server)
        save()
    }

    private fun checkDataStructure() {
        if (!data.has("received_guide")) data.add("received_guide", JsonArray())
        if (!data.has("karma")) data.add("karma", JsonObject())
        if (!data.has("kill_count")) data.add("kill_count", JsonObject())
        if (!data.has("last_session_summary")) data.add("last_session_summary", JsonObject())
        if (!data.has("player_cooldowns")) data.add("player_cooldowns", JsonObject())
        if (!data.has("wild_pokemon_personalities")) data.add("wild_pokemon_personalities", JsonObject())
        if (!data.has("quests")) {
            data.add("quests", JsonObject().apply {
                add("active_story", JsonObject())
                add("active_secondary", JsonArray())
                add("completed", JsonArray())
                add("abandoned", JsonArray())
            })
        }
    }

    fun cleanOrphanWildData(server: MinecraftServer) {
        val wildObj = data.getAsJsonObject("wild_pokemon_personalities") ?: return
        val protectedGivers = mutableSetOf<String>()
        val questsObj = data.getAsJsonObject("quests")
        if (questsObj != null) {
            val story = questsObj.getAsJsonObject("active_story")
            if (story != null && story.has("giverUuid")) {
                story.get("giverUuid")?.asString?.let { protectedGivers.add(it) }
            }
            val secondary = questsObj.getAsJsonArray("active_secondary")
            secondary?.forEach { el ->
                if (el.isJsonObject) {
                    el.asJsonObject.get("giverUuid")?.asString?.let { protectedGivers.add(it) }
                }
            }
        }

        val toRemove = mutableListOf<String>()
        wildObj.keySet().forEach { uuidStr ->
            if (uuidStr in protectedGivers) return@forEach
            val uuid = try { UUID.fromString(uuidStr) } catch (_: Exception) { null }
            if (uuid == null) {
                toRemove.add(uuidStr)
                return@forEach
            }
            val entity = server.allLevels.firstNotNullOfOrNull { level ->
                (level.getEntity(uuid) as? PokemonEntity)
                    ?: (level as? ServerLevel)?.allEntities?.firstOrNull { (it as? PokemonEntity)?.pokemon?.uuid == uuid } as? PokemonEntity
            }
            if (entity == null || !entity.isAlive || entity.isRemoved) {
                toRemove.add(uuidStr)
            }
        }
        if (toRemove.isNotEmpty()) {
            toRemove.forEach { wildObj.remove(it) }
            println("[CobbleBrain] Cleaned up ${toRemove.size} orphaned wild pokemon personalities.")
        }
    }

    fun migrateWildToPermanent(pokemon: com.cobblemon.mod.common.pokemon.Pokemon) {
        val uuidStr = pokemon.uuid.toString()
        val entityUuidStr = pokemon.entity?.uuid?.toString()
        val wildObj = data.getAsJsonObject("wild_pokemon_personalities") ?: return
        val wildData = wildObj.getAsJsonObject(uuidStr)
            ?: (if (entityUuidStr != null) wildObj.getAsJsonObject(entityUuidStr) else null)
            ?: return

        try {
            val personality = if (wildData.has("personality")) {
                com.google.gson.Gson().fromJson(wildData.getAsJsonObject("personality"), PokemonPersonality::class.java)
            } else null

            val memories = if (wildData.has("memories")) {
                val list = mutableListOf<Memory>()
                wildData.getAsJsonArray("memories")?.forEach { el ->
                    if (el.isJsonObject) {
                        val obj = el.asJsonObject
                        val participants = obj.getAsJsonArray("participants")?.map { it.asString } ?: emptyList()
                        val memory = obj.get("memory")?.asString ?: ""
                        val keywords = obj.getAsJsonArray("keywords")?.map { it.asString } ?: emptyList()
                        val createdTick = obj.get("createdTick")?.asLong ?: 0L
                        val playerMessage = obj.get("playerMessage")?.asString ?: ""
                        val isFavorite = obj.get("isFavorite")?.asBoolean ?: false
                        list.add(Memory(participants, memory, keywords, createdTick, playerMessage, isFavorite))
                    }
                }
                list
            } else emptyList()

            val displayName = pokemon.nickname?.string?.takeIf { it.isNotBlank() } ?: pokemon.species.name

            wildObj.remove(uuidStr)
            if (entityUuidStr != null) {
                wildObj.remove(entityUuidStr)
            }
            save()

            if (personality != null) {
                MemorySystem.savePersonality(uuidStr, personality, displayName, forcePermanent = true)
            }
            if (memories.isNotEmpty()) {
                MemorySystem.saveMemories(uuidStr, memories, displayName, forcePermanent = true)
            }

            println("[CobbleBrain] Migrated wild personality to permanent storage for ${pokemon.species.name} ($uuidStr)")
        } catch (e: Exception) {
            println("[CobbleBrain] Error migrating wild personality for $uuidStr: ${e.message}")
        }
    }

    fun setSessionSummary(playerUuid: String, summary: String) {
        val summaries = data.getAsJsonObject("last_session_summary") ?: JsonObject().also { data.add("last_session_summary", it) }
        summaries.addProperty(playerUuid, summary)
        save()
    }

    fun getSessionSummary(playerUuid: String): String? {
        val summaries = data.getAsJsonObject("last_session_summary") ?: return null
        return summaries.get(playerUuid)?.asString
    }

    fun clearSessionSummary(playerUuid: String) {
        val summaries = data.getAsJsonObject("last_session_summary") ?: return
        if (summaries.has(playerUuid)) {
            summaries.remove(playerUuid)
            save()
        }
    }

    fun setPlayerCooldown(playerUuid: String, key: String, timestamp: Long) {
        val cooldownsRoot = data.getAsJsonObject("player_cooldowns") ?: JsonObject().also { data.add("player_cooldowns", it) }
        val playerObj = cooldownsRoot.getAsJsonObject(playerUuid) ?: JsonObject().also { cooldownsRoot.add(playerUuid, it) }
        playerObj.addProperty(key, timestamp)
        save()
    }

    fun getPlayerCooldown(playerUuid: String, key: String): Long {
        val cooldownsRoot = data.getAsJsonObject("player_cooldowns") ?: return 0L
        val playerObj = cooldownsRoot.getAsJsonObject(playerUuid) ?: return 0L
        return playerObj.get(key)?.asLong ?: 0L
    }

    private fun ensureGuideArray() {
        if (!data.has("received_guide")) {
            data.add("received_guide", JsonArray())
        }
    }

    fun hasReceivedGuide(player: ServerPlayer): Boolean {
        ensureGuideArray()
        return data.getAsJsonArray("received_guide").any { it.asString == player.uuid.toString() }
    }

    private fun ensureTraditionalChineseNoticeArray() {
        if (!data.has("seen_chinese_trad_notice")) {
            data.add("seen_chinese_trad_notice", JsonArray())
        }
    }

    fun hasSeenTraditionalChineseNotice(playerUuid: String): Boolean {
        if (!::saveFile.isInitialized) return false
        ensureTraditionalChineseNoticeArray()
        return data.getAsJsonArray("seen_chinese_trad_notice").any { it.asString == playerUuid }
    }

    fun markTraditionalChineseNoticeSeen(playerUuid: String) {
        if (!::saveFile.isInitialized) return
        ensureTraditionalChineseNoticeArray()
        val array = data.getAsJsonArray("seen_chinese_trad_notice")
        if (array.none { it.asString == playerUuid }) {
            array.add(playerUuid)
            save()
        }
    }

    fun markGuideReceived(player: ServerPlayer) {
        ensureGuideArray()
        val array = data.getAsJsonArray("received_guide")
        array.add(player.uuid.toString())
        save()
    }

    fun save() {
        if (!::saveFile.isInitialized) return
        val file = saveFile
        val dataSnapshot = data.deepCopy()
        DiskWriteExecutor.submit {
            try {
                file.parentFile?.mkdirs()
                val tempFile = File(file.parentFile, "${file.name}.tmp")
                FileWriter(tempFile).use { writer ->
                    GsonBuilder().setPrettyPrinting().create().toJson(dataSnapshot, writer)
                }
                try {
                    java.nio.file.Files.move(
                        tempFile.toPath(),
                        file.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE
                    )
                } catch (_: Exception) {
                    java.nio.file.Files.move(
                        tempFile.toPath(),
                        file.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING
                    )
                }
            } catch (e: Exception) {
                println("Error saving world save data: ${e.message}")
            }
        }
    }

    var battleSpecies = listOf(
        // Kanto (20)
        "Pidgey", "Rattata", "Zubat", "Geodude", "Oddish",
        "Caterpie", "Weedle", "Ekans", "Sandshrew", "Poliwag",
        "Machop", "Magnemite", "Gastly", "Cubone", "Tentacool",
        "Venonat", "Paras", "Diglett", "Doduo", "Meowth",
        // Johto (15)
        "Sentret", "Hoothoot", "Mareep", "Wooper", "Spinarak",
        "Ledyba", "Slugma", "Swinub", "Remoraid", "Phanpy",
        "Aipom", "Natu", "Sunkern", "Snubbull",
        // Hoenn (15)
        "Wurmple", "Zigzagoon", "Lotad", "Wingull", "Shroomish",
        "Electrike", "Gulpin", "Numel", "Spoink", "Meditite",
        "Makuhita", "Aron", "Trapinch", "Baltoy", "Swablu",
        // Sinnoh (15)
        "Bidoof", "Starly", "Kricketot", "Buizel", "Shellos",
        "Cherubi", "Combee", "Glameow", "Stunky", "Bronzor",
        "Croagunk", "Finneon", "Snover", "Hippopotas", "Pachirisu",
        // Unova (15)
        "Patrat", "Purrloin", "Blitzle", "Sewaddle", "Roggenrola",
        "Tympole", "Venipede", "Cottonee", "Petilil", "Sandile",
        "Darumaka", "Trubbish", "Foongus", "Joltik", "Ducklett",
        // Kalos (15)
        "Fletchling", "Scatterbug", "Bunnelby", "Skiddo", "Pancham",
        "Espurr", "Inkay", "Binacle", "Helioptile", "Pumpkaboo",
        "Swirlix", "Spritzee", "Honedge", "Clauncher", "Litleo",
        // Alola (10)
        "Pikipek", "Yungoos", "Grubbin", "Cutiefly", "Rockruff",
        "Fomantis", "Salandit", "Stufful", "Crabrawler", "Bounsweet",
        // Galar (5)
        "Skwovet", "Rookidee", "Nickit", "Chewtle", "Wooloo"
    )

    val followers = mutableMapOf<String, Triple<PokemonEntity, ServerPlayer, FollowPlayerGoal>>()

    private fun ensureQuestsInitialized() {
        val quests = data.getAsJsonObject("quests") ?: JsonObject().also { data.add("quests", it) }
        
        if (!quests.has("active_story") || !quests.get("active_story").isJsonObject) {
            quests.add("active_story", JsonObject())
        }
        if (!quests.has("active_secondary") || !quests.get("active_secondary").isJsonArray) {
            quests.add("active_secondary", JsonArray())
        }
        if (!quests.has("completed") || !quests.get("completed").isJsonArray) {
            quests.add("completed", JsonArray())
        }
        if (!quests.has("abandoned") || !quests.get("abandoned").isJsonArray) {
            quests.add("abandoned", JsonArray())
        }
    }

    fun isWildGiverBusy(giver: PokemonEntity): Boolean {
        ensureQuestsInitialized()
        val entityUuidStr = giver.uuid.toString()
        val pokemonUuidStr = giver.pokemon.uuid.toString()
        val allActive = getSecondaryQuestsForAll()
        for (el in allActive) {
            if (!el.isJsonObject) continue
            val obj = el.asJsonObject
            if (obj.get("status")?.takeIf { it.isJsonPrimitive }?.asString != "IN_PROGRESS") continue
            val qGiverUuid = obj.get("giverUuid")?.takeIf { it.isJsonPrimitive }?.asString
            val qGiverPokemonUuid = obj.get("giverPokemonUuid")?.takeIf { it.isJsonPrimitive }?.asString
            if (qGiverUuid == entityUuidStr || qGiverPokemonUuid == pokemonUuidStr) {
                return true
            }
        }
        return false
    }

    fun startFollowingPlayer(giver: PokemonEntity, player: ServerPlayer) {
        if (vito.cobblebrain.sensors.isPokemonEntitySleeping(giver)) {
            vito.cobblebrain.sensors.stopRestAndSleep(giver.pokemon, giver, player.server)
        }
        // If already following the exact same live entity and player, don't add another goal;
        // otherwise replace stale references (e.g. after player rejoin or chunk reload).
        val key = giver.uuid.toString()
        val existing = followers[key]
        if (existing != null) {
            if (existing.first === giver && existing.second === player && !existing.first.isRemoved && !existing.second.isRemoved) {
                return
            }
            MobBridge.removeGoal?.invoke(existing.first, existing.third)
            followers.remove(key)
        }

        giver.setPersistenceRequired()
        giver.isNoAi = false

        val goal = FollowPlayerGoal(giver, player, 0.5, 10f, 7f, 35.0)
        val addGoal = MobBridge.addGoal ?: return
        addGoal(giver, 1, goal)

        followers[key] = Triple(giver, player, goal)
    }

    fun getSecondaryQuestsForAll(): JsonArray {
        ensureQuestsInitialized()
        val all = JsonArray()
        val questsObj = data.getAsJsonObject("quests")
        
        // Add secondary
        val secondary = questsObj.getAsJsonArray("active_secondary")
        secondary.forEach { all.add(it) }
        
        // Add story if exists
        val story = questsObj.get("active_story")
        if (story != null && story.isJsonObject && story.asJsonObject.size() > 0) {
            all.add(story)
        }
        
        return all
    }

    fun failQuest(playerUuid: String, giverUuid: String, type: String) {
        moveQuest(playerUuid, giverUuid, type, "FAILED")
    }

    fun findSafeBattleSpawnPos(level: ServerLevel, player: ServerPlayer): net.minecraft.core.BlockPos {
        val useSurface = level.canSeeSky(player.blockPosition()) && !level.dimensionType().hasCeiling()

        fun isValidStandPos(pos: net.minecraft.core.BlockPos): Boolean {
            if (pos.y <= level.minBuildHeight + 1 || pos.y >= level.maxBuildHeight - 2) return false
            val belowState = level.getBlockState(pos.below())
            if (belowState.isAir || !belowState.fluidState.isEmpty) return false
            val atState = level.getBlockState(pos)
            val aboveState = level.getBlockState(pos.above())
            return atState.fluidState.isEmpty &&
                aboveState.fluidState.isEmpty &&
                atState.getCollisionShape(level, pos).isEmpty &&
                aboveState.getCollisionShape(level, pos.above()).isEmpty
        }

        fun tryRange(minDist: Int, maxDist: Int, attempts: Int): net.minecraft.core.BlockPos? {
            repeat(attempts) {
                val angle = Random.nextDouble(0.0, kotlin.math.PI * 2.0)
                val dist = Random.nextDouble(minDist.toDouble(), maxDist.toDouble())
                val cx = player.blockX + (kotlin.math.cos(angle) * dist).toInt()
                val cz = player.blockZ + (kotlin.math.sin(angle) * dist).toInt()
                val probe = net.minecraft.core.BlockPos(cx, player.blockY, cz)
                if (!level.isLoaded(probe)) return@repeat

                if (useSurface) {
                    val sy = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, cx, cz)
                    val candidate = net.minecraft.core.BlockPos(cx, sy, cz)
                    if (isValidStandPos(candidate)) return candidate
                } else {
                    for (dy in 0..10) {
                        val offsets = if (dy == 0) intArrayOf(0) else intArrayOf(dy, -dy)
                        for (off in offsets) {
                            val candidate = net.minecraft.core.BlockPos(cx, player.blockY + off, cz)
                            if (isValidStandPos(candidate)) return candidate
                        }
                    }
                }
            }
            return null
        }

        return tryRange(12, 30, 16)
            ?: tryRange(6, 12, 8)
            ?: player.blockPosition()
    }

    fun spawnBattleQuestTarget(
        level: ServerLevel,
        player: ServerPlayer,
        giverUuid: UUID?,
        targetSpecies: String,
        targetLevel: Int
    ): PokemonEntity? {
        val nearbyWildPokemon = level.getEntitiesOfClass(PokemonEntity::class.java, player.boundingBox.inflate(48.0)) {
            it.uuid != giverUuid &&
                it.isAlive &&
                !it.isRemoved &&
                !it.isBattling &&
                it.pokemon.getOwnerUUID() == null &&
                it.pokemon.species.name.equals(targetSpecies, ignoreCase = true)
        }.minByOrNull { it.distanceTo(player) }

        if (nearbyWildPokemon != null) {
            nearbyWildPokemon.setPersistenceRequired()
            nearbyWildPokemon.setGlowingTag(true)
            nearbyWildPokemon.addEffect(MobEffectInstance(MobEffects.GLOWING, 999999, 0, false, false))
            return nearbyWildPokemon
        }

        val spawnPos = findSafeBattleSpawnPos(level, player)
        return WorldEventsSystem.spawnPokemon(
            level,
            targetSpecies,
            spawnPos.x,
            spawnPos.y,
            spawnPos.z,
            targetLevel,
            glowing = true
        )
    }

    fun createBattleQuest(
        player: ServerPlayer,
        giver: PokemonEntity,
        storyId: String? = null,
        requestedSpecies: String? = null
    ): Quest {
        ensureQuestsInitialized()
        val resolvedRequested = requestedSpecies?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
            val normalized = raw.lowercase().replace(" ", "").replace("-", "")
            com.cobblemon.mod.common.api.pokemon.PokemonSpecies.getByName(raw.lowercase())?.name
                ?: com.cobblemon.mod.common.api.pokemon.PokemonSpecies.getByName(normalized)?.name
        }
        val targetSpecies = resolvedRequested ?: battleSpecies.random()

        val level = player.serverLevel()

        // Calculate target level based on player's strongest Pokémon
        val strongestLevel = PokemonQuery.findActivePokemon(player).maxOfOrNull { it.level } ?: 20
        val minLevel = maxOf(5, strongestLevel - 2)
        val maxLevel = strongestLevel + 8
        val targetLevel = Random.nextInt(minLevel, maxLevel + 1)

        val targetPokemon = spawnBattleQuestTarget(level, player, giver.uuid, targetSpecies, targetLevel)

        val questObj = JsonObject().apply {
            addProperty("ownerUuid", player.uuid.toString())
            addProperty("giverUuid", giver.uuid.toString())
            addProperty("giverPokemonUuid", giver.pokemon.uuid.toString())
            addProperty("type", "BATTLE")
            addProperty("targetSpecies", targetSpecies)
            addProperty("targetLevel", targetLevel)
            addProperty("targetDimension", level.dimension().location().toString())
            if (targetPokemon != null) {
                addProperty("targetEntityUuid", targetPokemon.uuid.toString())
                addProperty("targetX", targetPokemon.blockX)
                addProperty("targetY", targetPokemon.blockY)
                addProperty("targetZ", targetPokemon.blockZ)
            }
            addProperty("status", "IN_PROGRESS")
            addProperty("giverSpecies", giver.pokemon.species.name)
            addProperty("questSummary", "This is a Battle quest!")
            addProperty("storyId", storyId ?: "generic")
            giver.pokemon.nickname?.string?.let { addProperty("giverNickname", it) }

            // novos campos
            addProperty("startTime", System.currentTimeMillis())
            
            val giverName = giver.pokemon.nickname?.string ?: giver.pokemon.species.resourceIdentifier.path
            addProperty("giverName", giverName)
        }

        val listName = if (storyId != null && storyId != "generic") "active_story" else "active_secondary"
        if (listName == "active_story") {
            data.getAsJsonObject("quests").add(listName, questObj)
        } else {
            data.getAsJsonObject("quests").getAsJsonArray(listName).add(questObj)
        }
        save()

        val quest = Quest(player, "BATTLE", true, storyId = storyId)
        quests.add(quest)

        val giverName = giver.pokemon.nickname?.string ?: giver.pokemon.species.resourceIdentifier.path
        println("IMPORTANT: $giverName asks you to defeat a $targetSpecies in battle!")

        startFollowingPlayer(giver, player)

        return quest
    }

    fun createItemQuest(player: ServerPlayer, giver: PokemonEntity, storyId: String? = null): Quest {
        ensureQuestsInitialized()
        val items = listOf(
            "leather", "bone", "stick", "bread", "sugar", "apple", "sweet_berries",
            "red_apricorn", "blue_apricorn", "yellow_apricorn", "green_apricorn", 
            "white_apricorn", "black_apricorn", "pink_apricorn",
            "oran_berry", "pecha_berry", "leppa_berry", "cheri_berry", 
            "rawst_berry", "aspear_berry", "persim_berry", "lum_berry", "sitrus_berry",
            "coal", "copper_ingot", "iron_ingot", "gold_ingot"
        )
        val target = items.random()
        val baseAmount = (3..10).random()

        val amount = when {
            target == "stick" -> baseAmount * 10
            target in listOf("leather", "bone", "coal", "bread", "sugar", "apple", "sweet_berries") || target.endsWith("_berry") -> baseAmount * 2
            else -> baseAmount
        }

        val questObj = JsonObject().apply {
            addProperty("ownerUuid", player.uuid.toString())
            addProperty("giverUuid", giver.uuid.toString())
            addProperty("giverPokemonUuid", giver.pokemon.uuid.toString())
            addProperty("type", "ITEM")
            addProperty("target", target)
            addProperty("amount", amount)
            addProperty("status", "IN_PROGRESS")
            addProperty("giverSpecies", giver.pokemon.species.name)
            addProperty("questSummary", "This is a Item quest!")
            addProperty("storyId", storyId ?: "generic")
            giver.pokemon.nickname?.string?.let { addProperty("giverNickname", it) }
            
            val giverName = giver.pokemon.nickname?.string ?: giver.pokemon.species.resourceIdentifier.path
            addProperty("giverName", giverName)
        }

        val listName = if (storyId != null && storyId != "generic") "active_story" else "active_secondary"
        if (listName == "active_story") {
            data.getAsJsonObject("quests").add(listName, questObj)
        } else {
            data.getAsJsonObject("quests").getAsJsonArray(listName).add(questObj)
        }
        save()

        val quest = Quest(player, "ITEM", true, target = target, amount = amount, storyId = storyId)
        quests.add(quest)

        val giverName = giver.pokemon.nickname?.string ?: giver.pokemon.species.resourceIdentifier.path
        println("IMPORTANT: $giverName asks you to bring $amount $target(s)!")
        startFollowingPlayer(giver, player)
        return quest
    }

    fun createAdviceQuest(player: ServerPlayer, giver: PokemonEntity, storyId: String? = null) {
        ensureQuestsInitialized()
        val issues = listOf(
            // --- pratical problems (survival) ---
            "hunger", "need for strength", "rivalry", "laziness", "procrastination", 
            "obsession with power", "struggle with discipline", "territory dispute", 
            "finding shelter", "noisy environment", "uncomfortable nest", 
            "lack of exercise", "extreme heat", "extreme cold", "dehydration", 
            "fear of storms", "noisy neighbors", "clumsiness", "lack of sleep", "fear of the dark",
            "choice of food", "combat techniques", "choice of where to live", "conflict with other pokemons",
            "fear of battle", "fear of humans",

            // --- sentimental problems ---
            "loneliness", "lost friend", "confusion", "boredom", 
            "fear of evolving", "lack of confidence", "homesickness",
            "curiosity", "wanderlust", "insecurity", 
            "desire for adventure", "fear of failure", "regret", "curiosity about humans", 
            "overthinking", "perfectionism", "guilt",
            "impatience", "stubbornness", "nightmares", "fear of the unknown", 
            "distrust of trainers", "desire to be unique", "curiosity about evolution", 
            "desire for freedom", "purpose of life"
        )
        val selectedIssue = issues.random()

        val questObj = JsonObject().apply {
            addProperty("ownerUuid", player.uuid.toString())
            addProperty("giverUuid", giver.uuid.toString())
            addProperty("giverPokemonUuid", giver.pokemon.uuid.toString())
            addProperty("type", "ADVICE")
            addProperty("status", "IN_PROGRESS")
            addProperty("giverSpecies", giver.pokemon.species.name)
            addProperty("questSummary", "Wants advice about $selectedIssue")
            addProperty("storyId", storyId ?: "generic")
            addProperty("issue", selectedIssue)
            addProperty("points", 0) // Start with 0 points
            giver.pokemon.nickname?.string?.let { addProperty("giverNickname", it) }
            
            val giverName = giver.pokemon.nickname?.string ?: giver.pokemon.species.resourceIdentifier.path
            addProperty("giverName", giverName)
        }

        val listName = if (storyId != null && storyId != "generic") "active_story" else "active_secondary"
        if (listName == "active_story") {
            data.getAsJsonObject("quests").add(listName, questObj)
        } else {
            data.getAsJsonObject("quests").getAsJsonArray(listName).add(questObj)
        }
        save()

        val quest = Quest(player, "ADVICE", true, storyId = storyId)
        quests.add(quest)

        val giverName = giver.pokemon.nickname?.string ?: giver.pokemon.species.resourceIdentifier.path
        println("IMPORTANT: $giverName has started an ADVICE quest about $selectedIssue!")
        startFollowingPlayer(giver, player)
    }

    @Suppress("unused")
    fun createLocationQuest(player: ServerPlayer, giver: PokemonEntity, storyId: String? = null): Quest {
        ensureQuestsInitialized()
        val level = player.level()
        val rand = java.util.Random()

        val targetX = player.blockX + rand.nextInt(800) - 400
        val targetZ = player.blockZ + rand.nextInt(800) - 400
        val targetY = level.getHeight(Heightmap.Types.MOTION_BLOCKING, targetX, targetZ)

        val questObj = JsonObject().apply {
            addProperty("ownerUuid", player.uuid.toString())
            addProperty("giverUuid", giver.uuid.toString())
            addProperty("giverPokemonUuid", giver.pokemon.uuid.toString())
            addProperty("type", "LOCATION")
            addProperty("targetX", targetX)
            addProperty("targetY", targetY)
            addProperty("targetZ", targetZ)
            addProperty("status", "IN_PROGRESS")
            addProperty("giverSpecies", giver.pokemon.species.name)
            addProperty("questSummary", "Go to the marked location")
            addProperty("storyId", storyId ?: "generic")
        }

        val listName = if (storyId != null && storyId != "generic") "active_story" else "active_secondary"
        if (listName == "active_story") {
            data.getAsJsonObject("quests").add(listName, questObj)
        } else {
            data.getAsJsonObject("quests").getAsJsonArray(listName).add(questObj)
        }
        save()

        val quest = Quest(player, "LOCATION", true, storyId = storyId)
        quests.add(quest)

        println("IMPORTANT: Go to coordinates: $targetX $targetY $targetZ")

        startFollowingPlayer(giver, player)

        return quest
    }

    fun createTreasureQuest(player: ServerPlayer, giver: PokemonEntity, storyId: String? = null): Quest {
        ensureQuestsInitialized()
        val rand = java.util.Random()

        // 1. Pick X and Z coordinates only (barrel spawns when player approaches loaded chunk)
        val targetX = player.blockX + rand.nextInt(400) - 200
        val targetZ = player.blockZ + rand.nextInt(400) - 200

        val questObj = JsonObject().apply {
            addProperty("ownerUuid", player.uuid.toString())
            addProperty("giverUuid", giver.uuid.toString())
            addProperty("giverPokemonUuid", giver.pokemon.uuid.toString())
            addProperty("type", "TREASURE")
            addProperty("targetX", targetX)
            addProperty("targetY", 0)
            addProperty("targetZ", targetZ)
            addProperty("spawned", false)
            addProperty("status", "IN_PROGRESS")
            addProperty("giverSpecies", giver.pokemon.species.name)
            addProperty("questSummary", "Find the hidden barrel near ($targetX, $targetZ)")
            addProperty("storyId", storyId ?: "generic")
            
            val giverName = giver.pokemon.nickname?.string ?: giver.pokemon.species.resourceIdentifier.path
            addProperty("giverName", giverName)
        }

        val listName = if (storyId != null && storyId != "generic") "active_story" else "active_secondary"
        if (listName == "active_story") {
            data.getAsJsonObject("quests").add(listName, questObj)
        } else {
            data.getAsJsonObject("quests").getAsJsonArray(listName).add(questObj)
        }
        save()

        val quest = Quest(player, "TREASURE", true, storyId = storyId)
        quests.add(quest)

        println("IMPORTANT: A treasure is hidden near coordinates: $targetX $targetZ")
        startFollowingPlayer(giver, player)

        return quest
    }

    @Suppress("unused")
    fun findQuest(giverUuid: String, type: String, status: String? = null): JsonObject? {
        val activeArray = data.getAsJsonObject("quests").getAsJsonArray("active_secondary")
        val storyObj = data.getAsJsonObject("quests").getAsJsonObject("active_story")
        
        val list = mutableListOf<JsonObject>()
        if (storyObj.size() > 0) list.add(storyObj)
        activeArray.forEach { list.add(it.asJsonObject) }
        
        return list.firstOrNull {
            val obj = it.asJsonObject
            obj.get("giverUuid").asString == giverUuid &&
                    obj.get("type").asString == type &&
                    (status == null || obj.get("status").asString == status)
        }
    }

    @Suppress("unused")
    fun getActiveItemQuest(player: ServerPlayer): JsonObject? {
        return getActiveQuests(player).firstOrNull { it.get("type").asString == "ITEM" }
    }

    fun getStoryQuest(player: ServerPlayer): JsonObject? {
        val quests = data.getAsJsonObject("quests") ?: return null
        val story = quests.get("active_story")
        if (story != null && story.isJsonObject && !story.asJsonObject.asMap().isEmpty()) {
            val sObj = story.asJsonObject
            if (sObj.get("ownerUuid")?.asString == player.uuid.toString()) {
                return sObj
            }
        }
        return null
    }

    fun getSecondaryQuests(player: ServerPlayer): List<JsonObject> {
        val quests = data.getAsJsonObject("quests") ?: return emptyList()
        val secondary = quests.getAsJsonArray("active_secondary") ?: return emptyList()
        return secondary.map { it.asJsonObject }.filter { it.get("ownerUuid")?.asString == player.uuid.toString() }
    }

    fun getActiveQuests(player: ServerPlayer): List<JsonObject> {
        val result = mutableListOf<JsonObject>()
        result.addAll(vito.cobblebrain.engine.StoryMissionManager.getActiveMissionsJson(player))
        getStoryQuest(player)?.let { result.add(it) }
        result.addAll(getSecondaryQuests(player))
        return result
    }

    fun getActiveQuest(player: ServerPlayer): JsonObject? {
        return getStoryQuest(player) ?: getSecondaryQuests(player).lastOrNull()
    }

    fun getGiverNameFromQuest(quest: JsonObject): String {
        // If nickname exists, use it
        if (quest.has("giverNickname")) {
            val nickname = quest.get("giverNickname").asString
            if (nickname.isNotBlank()) return nickname
        }
        // Otherwise, use species
        if (quest.has("giverSpecies")) {
            val species = quest.get("giverSpecies").asString
            if (species.isNotBlank()) return species
        }
        // Last fallback: UUID
        return quest.get("giverUuid").asString
    }

    // Move a quest from active to completed or abandoned
    fun moveQuest(ownerUuid: String, giverUuid: String, type: String, newStatus: String) {
        println("[DEBUG] moveQuest called with giverUuid=$giverUuid, type=$type, newStatus=$newStatus")

        val questsObj = data.getAsJsonObject("quests") ?: return
        val storyObj = questsObj.getAsJsonObject("active_story") ?: JsonObject()
        val secondaryArray = questsObj.getAsJsonArray("active_secondary") ?: JsonArray()
        val completedArray = questsObj.getAsJsonArray("completed") ?: JsonArray()
        val abandonedArray = questsObj.getAsJsonArray("abandoned") ?: JsonArray()

        var questObj: JsonObject?
        var foundInStory = false
        var foundElement: JsonElement? = null

        // Check story
        if (!storyObj.asMap().isEmpty() && 
            storyObj.get("giverUuid")?.asString == giverUuid &&
            storyObj.get("type").asString == type &&
            storyObj.get("ownerUuid").asString == ownerUuid) {
            questObj = storyObj
            foundInStory = true
        } else {
            // Check secondary
            foundElement = secondaryArray.firstOrNull {
                val obj = it.asJsonObject
                obj.get("giverUuid").asString == giverUuid &&
                        obj.get("type").asString == type &&
                        obj.get("ownerUuid").asString == ownerUuid
            }
            questObj = foundElement?.asJsonObject
        }

        if (questObj == null) {
            println("[DEBUG] No active quest found to move")
            return
        }

        println("[DEBUG] Quest found: $questObj")

        questObj.addProperty("status", newStatus)

        // Remove from active list
        if (foundInStory) {
            questsObj.add("active_story", JsonObject())
        } else {
            secondaryArray.remove(foundElement)
        }
        println("[DEBUG] Quest removida de active")

        // Add to correct list
        when (newStatus) {
            "COMPLETED" -> {
                completedArray.add(questObj)
                println("[DEBUG] Quest adicionada em completed")
            }

            "ABANDONED" -> {
                abandonedArray.add(questObj)
                println("[DEBUG] Quest adicionada em abandoned")
            }

            else -> println("[DEBUG] Status $newStatus não moveu para completed/abandoned")
        }

        save()
        println("[DEBUG] JSON saved after moveQuest")
        debugQuests()

        // If Pokémon was following, stop following
        followers[giverUuid]?.let { triple ->
            val pokemon = triple.first
            val goal = triple.third

            MobBridge.removeGoal?.invoke(pokemon, goal)

            pokemon.navigation.stop()
            followers.remove(giverUuid)
            DialogueSystem.discardSecondaryBubble(pokemon.uuid)

            println("[DEBUG] FollowGoal removed")
        }
    }

    fun adjustKarma(player: ServerPlayer, species: String, delta: Int) {
        if (!ConfigHandler.config.enableKarma) return
        println("[DEBUG] adjustKarma chamado para ${player.name.string} | espécie=$species | delta=$delta")
        val karmaRoot = data.getAsJsonObject("karma")
        val playerKey = player.uuid.toString()

        val playerObj = if (karmaRoot.has(playerKey)) {
            karmaRoot.getAsJsonObject(playerKey)
        } else {
            val newObj = JsonObject()
            karmaRoot.add(playerKey, newObj)
            newObj
        }

        val current = playerObj.get(species)?.asInt ?: 0
        val newValue = current + delta
        playerObj.addProperty(species, newValue)

        // Tier unlock messages
        val thresholds = mapOf(
            3 to "UNCOMMON",
            7 to "RARE",
            12 to "EPIC"
        )

        for ((limit, tier) in thresholds) {
            if (current < limit && newValue >= limit) {
                player.sendSystemMessage(
                    Component.literal("The Pokémon ")
                        .append(Component.literal(species).withStyle(ChatFormatting.YELLOW))
                        .append(Component.literal(" appreciate your help! Now you can receive ").withStyle(ChatFormatting.WHITE))
                        .append(Component.literal(tier).withStyle(if (tier == "EPIC") ChatFormatting.LIGHT_PURPLE else if (tier == "RARE") ChatFormatting.GOLD else ChatFormatting.AQUA))
                        .append(Component.literal(" items from this species!").withStyle(ChatFormatting.WHITE))
                )
            }
        }

        println("[DEBUG] Karma atualizado: $species = $newValue para ${player.name.string}")
        save()
    }

    // Debug: print current quest state
    fun debugQuests() {
        val questsObj = data.getAsJsonObject("quests")
        println("Active story quest: ${questsObj.getAsJsonObject("active_story")}")
        println("Active secondary quests: ${questsObj.getAsJsonArray("active_secondary")}")
        println("Completed quests: ${questsObj.getAsJsonArray("completed")}")
        println("Abandoned quests: ${questsObj.getAsJsonArray("abandoned")}")
        println("Karma: ${data.getAsJsonObject("karma")}")
    }

    fun adjustKillCount(player: ServerPlayer, species: String, delta: Int) {
        println("[DEBUG] adjustKillCount chamado para ${player.name.string} | espécie=$species | delta=$delta")
        val killRoot = data.getAsJsonObject("kill_count")
        val playerKey = player.uuid.toString()

        val playerObj = if (killRoot.has(playerKey)) {
            killRoot.getAsJsonObject(playerKey)
        } else {
            val newObj = JsonObject()
            killRoot.add(playerKey, newObj)
            newObj
        }

        val current = playerObj.get(species)?.asInt ?: 0
        val newValue = current + delta
        playerObj.addProperty(species, newValue)
        println("[DEBUG] Kill count atualizado: $species = $newValue para ${player.name.string}")
        save()
    }
    fun giveCobblebrainGuide(player: ServerPlayer) {
        val book = ItemStack(Items.WRITTEN_BOOK)

        fun clickablePage(text: String, page: Int): Component {
            return Component.literal(text)
                .withStyle(ChatFormatting.BLUE, ChatFormatting.UNDERLINE)
                .withStyle {
                    it.withClickEvent(
                        ClickEvent(ClickEvent.Action.CHANGE_PAGE, page.toString())
                    )
                }
        }

        val pages = listOf(
            Component.literal("")
                .append(Component.literal("COBBLEBRAIN MANUAL\n").withStyle(ChatFormatting.BOLD))
                .append("Select a section:\n")
                .append(clickablePage("Setup", 2)).append("\n")
                .append(clickablePage("Talk to Pokemon", 5)).append("\n")
                .append(clickablePage("Voice Input (STT)", 6)).append("\n")
                .append(clickablePage("Actions", 7)).append("\n")
                .append(clickablePage("Quests", 9)).append("\n")
                .append(clickablePage("Karma", 14)).append("\n")
                .append(clickablePage("Raids", 17)).append("\n")
                .append(clickablePage("Other Mechanics", 18)).append("\n")
                .append(clickablePage("Settings", 19)).append("\n"),

            // PAGE 2 - SETUP
            Component.literal("")
                .append(Component.literal("RECOMMENDED SETUP\n\n").withStyle(ChatFormatting.BOLD))
                .append("1. Create an account in ")
                .append(
                    Component.literal("Player2")
                        .withStyle(ChatFormatting.BLUE, ChatFormatting.UNDERLINE)
                        .withStyle {
                            it.withClickEvent(
                                ClickEvent(
                                    ClickEvent.Action.OPEN_URL,
                                    "https://player2.game/"
                                )
                            )
                        }
                )
                .append("\n2. Install the app and log in\n")
                .append("3. Choose a chat model inside the app\n\n")
                .append("Cheaper models = -power but +playtime\n\n")
                .append(
                    Component.literal("Youtube tutorial!")
                        .withStyle(ChatFormatting.RED, ChatFormatting.UNDERLINE)
                        .withStyle {
                            it.withClickEvent(
                                ClickEvent(
                                    ClickEvent.Action.OPEN_URL,
                                    "https://youtu.be/tPInNexUEmM"
                                )
                            )
                        }
                )
                .append("\n"),

            // PAGE 3 - ALTERNATIVE SETUP
            Component.literal("")
                .append(Component.literal("ALTERNATIVE SETUP (1/2)\n\n").withStyle(ChatFormatting.BOLD))
                .append("You can use any API compatible with\n")
                .append("the OpenAI format.\n\n")
                .append("Examples:\n")
                .append("- OpenRouter\n")
                .append("- Google AI Studio\n\n")
                .append(
                    Component.literal("Youtube tutorial!")
                        .withStyle(ChatFormatting.RED, ChatFormatting.UNDERLINE)
                        .withStyle {
                            it.withClickEvent(
                                ClickEvent(
                                    ClickEvent.Action.OPEN_URL,
                                    "https://youtu.be/i4OzYmMDzP0"
                                )
                            )
                        }
                ),

            // PAGE 4 - OFFLINE MODE
            Component.literal("")
                .append(Component.literal("ALTERNATIVE SETUP (2/2)\n\n").withStyle(ChatFormatting.BOLD))
                .append("Play offline without ")
                .append("internet or AI.\n\n")
                .append("In Settings [Y]:\n")
                .append("Enable 'Offline Mode' and\n")
                .append("'Offline Talk Mode' (or\n")
                .append("pick the Offline preset).\n\n"),

            // PAGE 5 - TALKING TO POKEMON
            Component.literal("")
                .append(Component.literal("TALKING TO POKEMON\n\n").withStyle(ChatFormatting.BOLD))
                .append("You have two ways to communicate.\n\n")
                .append("Private Mode:\n")
                .append("Use /mpk to send a message.\n")
                .append("Only you will see your sent text.\n\n")
                .append("Chat Mode:\n")
                .append("Enable 'Listen to Chat'.\n")
                .append("Pokemon react to normal chat.\n")
                .append("Other players can see your message."),

            // PAGE 6 - VOICE INPUT (STT)
            Component.literal("")
                .append(Component.literal("VOICE INPUT (STT)\n\n").withStyle(ChatFormatting.BOLD))
                .append("Speak directly to Pokémon ")
                .append("using your microphone!\n")
                .append("Hold [H] and speak, then ")
                .append("release to send dialogue.\n")
                .append("Requirements:\n")
                .append("- Install the 'MCMti' mod\n")
                .append("- Enable 'STT' in Settings [Y]."),

            // PAGE 7 - ACTIONS
            Component.literal("")
                .append(Component.literal("ACTIONS\n\n").withStyle(ChatFormatting.BOLD))
                .append("Ask your Pokémon to perform actions.\n")
                .append("Check the Action HUD to see all\n")
                .append("available actions.\n\n")
                .append("General (gray) actions are always\n")
                .append("available.\n\n"),

            // PAGE 8 - TYPE ACTIONS
            Component.literal("")
                .append("Type (colored) actions unlock when a\n")
                .append("Pokémon of that PRIMARY type\n")
                .append("joins your team.\n\n")
                .append("Action colors match their\n")
                .append("Pokémon type (e.g. orange = Fire)."),

            // PAGE 9 - QUESTS
            Component.literal("")
                .append(Component.literal("QUESTS\n\n").withStyle(ChatFormatting.BOLD))
                .append("Wild Pokemon may generate quests\n")
                .append("during spontaneous dialogue.\n\n")
                .append("You can change this in settings.\n\n")
                .append("There are currently 4 types of quests."),

            // PAGE 10 - QUEST TYPES: ITEM & BATTLE
            Component.literal("")
                .append(Component.literal("QUEST TYPES\n\n").withStyle(ChatFormatting.BOLD))
                .append("ITEM QUEST\n")
                .append("Drop specific items to the Pokemon.\n\n")
                .append("BATTLE QUEST\n")
                .append("Defeat the target in a Pokemon battle.\n")
                .append("The target glows nearby to help\n")
                .append("you find it.\n")
                .append("Killing outside battle does not count.\n\n"),

            // PAGE 11 - ADVICE QUEST
            Component.literal("")
                .append("ADVICE QUEST\n")
                .append("Give some advice to make the Pokemon happy.\n")
                .append("Multiple solutions are possible."),

            // PAGE 12 - LOST ITEM SEARCH
            Component.literal("")
                .append("LOST ITEM SEARCH\n")
                .append("find the lost Pokemon item barrel\n" +
                        "you must find and open it to complete the mission\n"),

            // PAGE 13 - QUEST REWARDS
            Component.literal("")
                .append(Component.literal("QUEST REWARDS\n\n").withStyle(ChatFormatting.BOLD))
                .append("Completing quests grants Karma.\n\n")
                .append("High Karma may give rewards such as:\n")
                .append("- Berries\n")
                .append("- EXP Candy\n")
                .append("- Rare items\n\n")
                .append("You can modify quest chance\n")
                .append("in 'wild quest chance' setting."),

            // PAGE 14 - KARMA SYSTEM
            Component.literal("")
                .append(Component.literal("KARMA SYSTEM\n\n").withStyle(ChatFormatting.BOLD))
                .append("Karma represents how much\n")
                .append("a species respects you.\n\n")
                .append("Each species tracks you separately.\n\n")
                .append("Use /cobblebrain karma\n")
                .append("to view your Karma.\n\n"),

            // PAGE 15 - KARMA TOGGLE
            Component.literal("")
                .append("The karma system can be enabled or disabled with 'Enable Karma' in settings [Y]\n"),

            // PAGE 16 - +/- KARMA
            Component.literal("")
                .append("+Karma:\n")
                .append(" °Complete quests\n\n")
                .append("-Karma:\n")
                .append(" °Defeat or kill Pokémon\n")
                .append(" °Annoy Pokémon in quests\n\n")
                .append("Better karma = Better rewards in quests.\n"),

            // PAGE 17 - RAID DETAILS
            Component.literal("")
                .append(Component.literal("RAID DETAILS\n\n").withStyle(ChatFormatting.BOLD))
                .append("Raids may occur when Karma\n")
                .append("becomes lower than -8.\n\n")
                .append("Maximum difficulty at\n")
                .append("-30 Karma.\n\n")
                .append("Disable them anytime with\n")
                .append("'Schedule Raids'\n\n."),

            // PAGE 18 - OTHER MECHANICS
            Component.literal("")
                .append(Component.literal("OTHER MECHANICS\n\n").withStyle(ChatFormatting.BOLD))
                .append("Guaranteed catch: Convince wild Pokémon for 100% catch rate on next ball.\n\n")
                .append("Food effect: EAT can grant buffs & XP based on food given."),

            // PAGE 19 - GAMEPLAY SETTINGS
            Component.literal("")
                .append(Component.literal("GAMEPLAY SETTINGS\n\n").withStyle(ChatFormatting.BOLD))
                .append("Press Y to open settings.\n")
                .append("Most gameplay features can\n")
                .append("be enabled, disabled or\n")
                .append("customized.\n\n")
                .append("Hover options to read\n")
                .append("their description."),

            // PAGE 20 - PROMPT SETTINGS
            Component.literal("")
                .append(Component.literal("PROMPT SETTINGS\n\n").withStyle(ChatFormatting.BOLD))
                .append("The 'Instructs' setting works as a global prompt. ")
                .append("You can define how the AI or Pokémon behave, think and respond.\n\n")
                .append("Use the 'Personality Editor' to view and customize unique traits of your Pokémon.\n"),
        )

        val content = WrittenBookContent(
            Filterable.passThrough("Cobblebrain Guide"),
            "Vito",
            0,
            pages.map { Filterable.passThrough(it) },
            false
        )

        book.set(DataComponents.WRITTEN_BOOK_CONTENT, content)

        player.addItem(book)
    }
}
