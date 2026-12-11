package vito.cobblebrain.sensors

import com.cobblemon.mod.common.api.pokemon.experience.ExperienceSource
import com.cobblemon.mod.common.battles.BattleRegistry
import com.cobblemon.mod.common.entity.pokemon.PokemonEntity
import net.minecraft.ChatFormatting
import vito.cobblebrain.social.CobblebrainWorldSave
import vito.cobblebrain.social.MobBridge
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.core.Holder
import net.minecraft.core.component.DataComponents
import net.minecraft.core.particles.DustParticleOptions
import net.minecraft.core.particles.ParticleOptions
import net.minecraft.core.particles.ParticleTypes
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.core.registries.Registries
import net.minecraft.network.chat.Component
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.sounds.SoundEvents
import net.minecraft.sounds.SoundSource
import net.minecraft.tags.StructureTags
import net.minecraft.tags.TagKey
import net.minecraft.world.InteractionHand
import net.minecraft.world.effect.MobEffect
import net.minecraft.world.effect.MobEffectInstance
import net.minecraft.world.effect.MobEffects
import net.minecraft.world.entity.EntityType
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.entity.LivingEntity
import net.minecraft.world.entity.Mob
import net.minecraft.world.entity.Pose
import net.minecraft.world.entity.MobCategory
import net.minecraft.world.entity.TamableAnimal
import net.minecraft.world.entity.ai.goal.FollowOwnerGoal
import net.minecraft.world.entity.ai.goal.Goal
import net.minecraft.world.entity.ai.goal.LookAtPlayerGoal
import net.minecraft.world.entity.ai.goal.RandomLookAroundGoal
import net.minecraft.world.entity.item.ItemEntity
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.entity.monster.Ghast
import net.minecraft.world.entity.monster.Monster
import net.minecraft.world.entity.projectile.SmallFireball
import net.minecraft.world.food.FoodProperties
import net.minecraft.world.item.BowItem
import net.minecraft.world.item.Item
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.item.component.Fireworks
import net.minecraft.world.item.crafting.RecipeType
import net.minecraft.world.item.crafting.SingleRecipeInput
import net.minecraft.world.item.enchantment.Enchantments
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.CropBlock
import net.minecraft.world.level.block.SaplingBlock
import net.minecraft.world.level.levelgen.Heightmap
import net.minecraft.world.level.levelgen.structure.Structure
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.Vec3
import org.joml.Vector3f
import vito.cobblebrain.config.ConfigHandler.config
import vito.cobblebrain.social.PingManager
import vito.cobblebrain.social.RecentEventsSystem
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

data class PokemonCommand(
    val pokemonName: String,
    val action: String,
    val target: String? = null
)

data class FishingSpot(
    val pos: BlockPos,
    val deep: Boolean
)


fun parseCommand(line: String): PokemonCommand? {
    if (!line.startsWith("#")) return null
    val parts = line.removePrefix("#").split(":")
    if (parts.size < 2) return null

    val pokemonName = parts[0].replace(Regex("\\s*\\(.*?\\)"), "").substringBefore(" ").substringBefore("#").trim()
    val rawAction = parts[1].trim().lowercase().substringBefore("#").trim()
    var action = if (rawAction.startsWith("debuff enemy") || rawAction.startsWith("debuff_enemy")) {
        "debuff enemy"
    } else {
        rawAction.substringBefore(" ").trim()
    }
    val target = if (parts.size >= 3) parts[2].replace(Regex("\\s*\\(.*?\\)"), "").substringBefore(" ").substringBefore("#").trim().takeIf { it.isNotEmpty() } else null
    
    action = when (action) {
        "a" -> "attack"
        "h" -> "hostile"
        "e" -> "eat"
        "b" -> "buff"
        "d", "debuff", "debuff enemy", "debuff_enemy" -> "debuff enemy"
        "s" -> "rest"
        "p" -> "protect"
        "i" -> "idle"
        "c" -> "cook"
        "r" -> "repair"
        "g" -> "grow"
        "sh" -> "shift"
        "f" -> "fish"
        "n" -> "nightmare"
        "l" -> "light"
        "sc" -> "scout"
        "t" -> "teleport"
        "ex" -> "excavate"
        "bu" -> "build"
        "dm" -> "excavate"
        "so", "song" -> "song"
        else -> action
    }
    
    println("$pokemonName action detected: $action" + (if (target != null) " target: $target" else ""))

    return PokemonCommand(pokemonName, action, target)
}

// Global command state
object CommandState {
    val activeCommands: MutableMap<UUID, String> = ConcurrentHashMap()
    val activeTargets: MutableMap<UUID, UUID> = ConcurrentHashMap()

    // Irritation tracking: Minecraft Entity UUID -> Expiration Timestamp (epoch ms)
    val irritatedEntities: MutableMap<UUID, Long> = ConcurrentHashMap()
    val irritatedPokemon: MutableMap<UUID, Long> get() = irritatedEntities

    // Physical attack tracking: Minecraft Entity UUID -> Map of (Attacker UUID -> Timestamp of attack)
    val physicallyAttackedPokemon: MutableMap<UUID, ConcurrentHashMap<UUID, Long>> = ConcurrentHashMap()

    fun isWildIrritated(entityUuid: UUID, now: Long = System.currentTimeMillis()): Boolean {
        val expiry = irritatedEntities[entityUuid] ?: return false
        if (now > expiry) {
            irritatedEntities.remove(entityUuid)
            return false
        }
        return true
    }

    fun isPokemonIrritated(pokemonId: UUID, now: Long = System.currentTimeMillis()): Boolean =
        isWildIrritated(pokemonId, now)

    fun setPokemonIrritated(pokemonId: UUID, durationMs: Long = 60_000L, now: Long = System.currentTimeMillis()) {
        irritatedEntities[pokemonId] = now + durationMs
    }

    fun clearPokemonIrritation(pokemonId: UUID) {
        irritatedEntities.remove(pokemonId)
    }

    fun recordPhysicalAttack(pokemonId: UUID, attackerId: UUID?, now: Long = System.currentTimeMillis()) {
        if (attackerId == null) return
        physicallyAttackedPokemon.computeIfAbsent(pokemonId) { ConcurrentHashMap() }[attackerId] = now
    }

    fun wasPhysicallyAttackedBy(pokemon: LivingEntity, attacker: LivingEntity?, now: Long = System.currentTimeMillis(), windowMs: Long = 60_000L): Boolean {
        if (attacker == null) return false
        val attackers = physicallyAttackedPokemon[pokemon.uuid]
        if (attackers != null) {
            val time = attackers[attacker.uuid]
            if (time != null && (now - time) <= windowMs) return true
        }
        val lastHurt = pokemon.lastHurtByMob
        if (lastHurt != null && lastHurt.uuid == attacker.uuid) {
            val ticksSinceHurt = pokemon.tickCount - pokemon.lastHurtByMobTimestamp
            if (ticksSinceHurt in 0..1200) {
                return true
            }
        }
        return false
    }

    fun clearPhysicalAttack(pokemonId: UUID) {
        physicallyAttackedPokemon.remove(pokemonId)
    }
}

// Stores removed goals to restore later
private val disabledGoals: MutableMap<UUID, List<Goal>> = mutableMapOf()

private fun enterAttackMode(pokemon: Mob) {
    if (disabledGoals.containsKey(pokemon.uuid)) {
        pokemon.isAggressive = true
        return
    }
    val getGoals = MobBridge.getGoals ?: return
    val toDisable = getGoals(pokemon)
        .filter { it is FollowOwnerGoal || it.javaClass.simpleName.contains("Follow", ignoreCase = true) }

    if (toDisable.isNotEmpty()) {
        disabledGoals[pokemon.uuid] = toDisable
        toDisable.forEach { MobBridge.removeGoal?.invoke(pokemon, it) }
    }
    pokemon.isAggressive = true
}

fun safeClearTarget(mob: Mob) {
    try {
        mob.brain.eraseMemory(net.minecraft.world.entity.ai.memory.MemoryModuleType.ATTACK_TARGET)
    } catch (_: Exception) {
    }
    try {
        if (mob.target != null) {
            mob.target = null
        }
    } catch (_: NullPointerException) {
        // Cobblemon's PokemonEntity.setTarget(null) can throw NPE when target is null
    } catch (_: Exception) {
    }
}

private fun exitAttackMode(pokemon: Mob) {
    val currentCmd = CommandState.activeCommands[pokemon.uuid]
    if (currentCmd != "rest" && currentCmd != "sit") {
        disabledGoals.remove(pokemon.uuid)?.forEach { goal ->
            val addGoal = MobBridge.addGoal ?: return
            addGoal(pokemon, 2, goal)
        }
    }

    pokemon.isAggressive = false
    safeClearTarget(pokemon)
    CommandState.clearPokemonIrritation(pokemon.uuid)
    CommandState.clearPhysicalAttack(pokemon.uuid)
}

// Attack cooldown per Pokémon
private val attackCooldowns: MutableMap<UUID, Int> = mutableMapOf()

// Idle/protect counter
private val chaseCooldown: MutableMap<UUID, Int> = mutableMapOf()

val biteCooldown = mutableMapOf<UUID, Int>()
val eatIdleTimer = mutableMapOf<UUID, Int>()
val cookCooldown = mutableMapOf<UUID, Int>()
val growCooldowns = mutableMapOf<UUID, Int>()

val fishState = mutableMapOf<UUID, String>()
val fishTimer = mutableMapOf<UUID, Int>()
val fishTargetWater = mutableMapOf<UUID, BlockPos>()
val fishLoot = mutableMapOf<UUID, ItemStack>()
val fishDeepSpot = mutableMapOf<UUID, Boolean>()
val fishMoveTimer = mutableMapOf<UUID, Int>()

val nightmareDuration = mutableMapOf<UUID, Int>()
val nightmareCooldown = mutableMapOf<UUID, Int>()
val nightmareFearTimer = mutableMapOf<UUID, Int>()

val lightBlocks = mutableMapOf<UUID, BlockPos>()

data class CarpetInfo(
    val levelKey: net.minecraft.resources.ResourceKey<Level>,
    val pos: BlockPos,
    val previousState: net.minecraft.world.level.block.state.BlockState
)

val activeCarpets = ConcurrentHashMap<UUID, CarpetInfo>()
val restTicks = ConcurrentHashMap<UUID, Int>()
val restHealTimer = ConcurrentHashMap<UUID, Int>()
val sleepingState = ConcurrentHashMap<UUID, Boolean>()

fun getWoolCarpetForType(type: String): net.minecraft.world.level.block.Block {
    return when (type.lowercase()) {
        "fire" -> Blocks.RED_CARPET
        "water" -> Blocks.BLUE_CARPET
        "grass" -> Blocks.GREEN_CARPET
        "electric" -> Blocks.YELLOW_CARPET
        "ice" -> Blocks.LIGHT_BLUE_CARPET
        "fighting" -> Blocks.ORANGE_CARPET
        "poison" -> Blocks.PURPLE_CARPET
        "ground" -> Blocks.BROWN_CARPET
        "flying" -> Blocks.CYAN_CARPET
        "psychic" -> Blocks.MAGENTA_CARPET
        "bug" -> Blocks.LIME_CARPET
        "rock" -> Blocks.GRAY_CARPET
        "ghost" -> Blocks.BLACK_CARPET
        "dragon" -> Blocks.PURPLE_CARPET
        "steel" -> Blocks.LIGHT_GRAY_CARPET
        "dark" -> Blocks.BLACK_CARPET
        "fairy" -> Blocks.PINK_CARPET
        else -> Blocks.WHITE_CARPET
    }
}

fun updateWoolCarpet(pokemon: PokemonEntity, primaryType: String) {
    val level = pokemon.level() as? ServerLevel ?: return
    val currentInfo = activeCarpets[pokemon.uuid]
    if (currentInfo != null && currentInfo.levelKey == level.dimension()) {
        val distSqr = pokemon.distanceToSqr(
            currentInfo.pos.x + 0.5,
            currentInfo.pos.y.toDouble(),
            currentInfo.pos.z + 0.5
        )
        if (distSqr < 4.0) {
            return
        }
    }

    if (currentInfo != null) {
        removeWoolCarpet(pokemon.uuid, level.server)
    }

    val targetPos = pokemon.blockPosition()
    val currentState = level.getBlockState(targetPos)
    if (currentState.isAir || currentState.canBeReplaced()) {
        val carpetBlock = getWoolCarpetForType(primaryType)
        activeCarpets[pokemon.uuid] = CarpetInfo(
            levelKey = level.dimension(),
            pos = targetPos,
            previousState = currentState
        )
        level.setBlockAndUpdate(targetPos, carpetBlock.defaultBlockState())
    }
}

fun removeWoolCarpet(pokemonId: UUID, server: MinecraftServer) {
    val info = activeCarpets.remove(pokemonId) ?: return
    val level = server.getLevel(info.levelKey) ?: return
    val currentBlock = level.getBlockState(info.pos).block
    val positionStillUsedByOther = activeCarpets.values.any { it.pos == info.pos && it.levelKey == info.levelKey }
    if (!positionStillUsedByOther) {
        if (currentBlock is net.minecraft.world.level.block.WoolCarpetBlock) {
            level.setBlockAndUpdate(info.pos, info.previousState)
        }
    }
}

private object CobblemonSleepBridge {
    private val behaviourFlagClass: Class<*>? by lazy {
        try {
            Class.forName("com.cobblemon.mod.common.entity.pokemon.PokemonBehaviourFlag")
        } catch (_: Throwable) {
            null
        }
    }

    private val sleepingFlag: Any? by lazy {
        try {
            behaviourFlagClass?.enumConstants?.firstOrNull { (it as? Enum<*>)?.name == "SLEEPING" }
        } catch (_: Throwable) {
            null
        }
    }

    private val getBehaviourFlagMethod by lazy {
        try {
            behaviourFlagClass?.let { PokemonEntity::class.java.getMethod("getBehaviourFlag", it) }
        } catch (_: Throwable) {
            null
        }
    }

    private val setBehaviourFlagMethod by lazy {
        try {
            behaviourFlagClass?.let {
                PokemonEntity::class.java.getMethod("setBehaviourFlag", it, Boolean::class.javaPrimitiveType)
            }
        } catch (_: Throwable) {
            null
        }
    }

    private val setSleepingMethod by lazy {
        try {
            PokemonEntity::class.java.getMethod("setSleeping", Boolean::class.javaPrimitiveType)
        } catch (_: Throwable) {
            null
        }
    }

    private val getCurrentPoseTypeMethod by lazy {
        try {
            PokemonEntity::class.java.getMethod("getCurrentPoseType")
        } catch (_: Throwable) {
            null
        }
    }

    private val pokemonSleepingMemory: Any? by lazy {
        try {
            val memoriesClass = Class.forName("com.cobblemon.mod.common.api.ai.CobblemonMemories")
            val instance = try { memoriesClass.getField("INSTANCE").get(null) } catch (_: Throwable) { null }
            try {
                memoriesClass.getMethod("getPOKEMON_SLEEPING").invoke(instance)
            } catch (_: Throwable) {
                memoriesClass.getField("POKEMON_SLEEPING").get(instance)
            }
        } catch (_: Throwable) {
            null
        }
    }

    private val eraseMemoryMethod by lazy {
        try {
            net.minecraft.world.entity.ai.Brain::class.java.getMethod(
                "eraseMemory",
                net.minecraft.world.entity.ai.memory.MemoryModuleType::class.java
            )
        } catch (_: Throwable) {
            null
        }
    }

    fun isNativeSleeping(pokeEntity: PokemonEntity): Boolean {
        try {
            val flag = sleepingFlag
            val getter = getBehaviourFlagMethod
            if (flag != null && getter != null && getter.invoke(pokeEntity, flag) == true) {
                return true
            }
        } catch (_: Throwable) {}

        try {
            val poseName = getCurrentPoseTypeMethod?.invoke(pokeEntity)?.toString()
            if (poseName.equals("SLEEP", ignoreCase = true)) {
                return true
            }
        } catch (_: Throwable) {}

        return false
    }

    fun clearNativeSleep(pokeEntity: PokemonEntity) {
        val wasNativeSleeping = isNativeSleeping(pokeEntity)
        try {
            val flag = sleepingFlag
            val setter = setBehaviourFlagMethod
            if (flag != null && setter != null) {
                setter.invoke(pokeEntity, flag, false)
            }
        } catch (_: Throwable) {}

        try {
            setSleepingMethod?.invoke(pokeEntity, false)
        } catch (_: Throwable) {}

        try {
            val memory = pokemonSleepingMemory
            if (memory != null) {
                eraseMemoryMethod?.invoke(pokeEntity.brain, memory)
            }
        } catch (_: Throwable) {}

        if (wasNativeSleeping) {
            try {
                pokeEntity.brain.setActiveActivityIfPossible(net.minecraft.world.entity.schedule.Activity.IDLE)
            } catch (_: Throwable) {}
        }
    }
}

fun isPokemonEntitySleeping(entity: PokemonEntity): Boolean {
    if (entity.pokemon.status?.status?.name?.path?.lowercase() == "sleep") return true
    if (entity.isSleeping || entity.pose == Pose.SLEEPING) return true
    if (sleepingState[entity.uuid] == true || sleepingState[entity.pokemon.uuid] == true) return true
    return CobblemonSleepBridge.isNativeSleeping(entity)
}

fun stopRestAndSleep(
    pokemon: com.cobblemon.mod.common.pokemon.Pokemon,
    entity: Mob? = (pokemon.entity as? Mob) ?: vito.cobblebrain.currentServer?.allLevels?.firstNotNullOfOrNull { it.getEntity(pokemon.uuid) as? Mob },
    server: MinecraftServer? = entity?.server ?: vito.cobblebrain.currentServer
) {
    val pokeUuid = pokemon.uuid
    val entityUuid = entity?.uuid

    // 1. Clear Cobblemon persistent sleep status condition
    try {
        if (pokemon.status?.status?.name?.path?.lowercase() == "sleep") {
            pokemon.status = null
        }
    } catch (_: Throwable) {}

    // 2. Clear resting / sitting actions from CommandState
    if (CommandState.activeCommands[pokeUuid] in listOf("rest", "sit")) {
        CommandState.activeCommands.remove(pokeUuid)
    }
    if (entityUuid != null && CommandState.activeCommands[entityUuid] in listOf("rest", "sit")) {
        CommandState.activeCommands.remove(entityUuid)
    }

    // 3. Clear all tracking states for both UUIDs
    sleepingState.remove(pokeUuid)
    restTicks.remove(pokeUuid)
    restHealTimer.remove(pokeUuid)
    announcedStates.remove(pokeUuid)

    if (entityUuid != null) {
        sleepingState.remove(entityUuid)
        restTicks.remove(entityUuid)
        restHealTimer.remove(entityUuid)
        announcedStates.remove(entityUuid)
    }

    // 4. Remove any wool carpets
    val srv = server ?: (entity?.level() as? ServerLevel)?.server ?: vito.cobblebrain.currentServer
    if (srv != null) {
        removeWoolCarpet(pokeUuid, srv)
        if (entityUuid != null) removeWoolCarpet(entityUuid, srv)
    } else {
        activeCarpets.remove(pokeUuid)
        if (entityUuid != null) activeCarpets.remove(entityUuid)
    }

    // 5. Reset entity pose, sitting state, and sleeping animations/goals
    if (entity != null) {
        entity.pose = Pose.STANDING
        (entity as? TamableAnimal)?.isOrderedToSit = false
        (entity as? TamableAnimal)?.isInSittingPose = false
        try {
            entity.stopSleeping()
        } catch (_: Throwable) {}
        if (entity is PokemonEntity) {
            CobblemonSleepBridge.clearNativeSleep(entity)
        }
        restoreFollowGoal(entity)
    }
}

fun isBattleBlockingRest(ownerUuid: UUID?, entity: Mob?): Boolean {
    if (ownerUuid != null && BattleRegistry.getBattleByParticipatingPlayerId(ownerUuid) != null) {
        return true
    }
    return (entity as? PokemonEntity)?.isBattling == true
}

fun cancelRestForBattle(
    pokemon: com.cobblemon.mod.common.pokemon.Pokemon,
    entity: Mob? = (pokemon.entity as? Mob) ?: vito.cobblebrain.currentServer?.allLevels?.firstNotNullOfOrNull { it.getEntity(pokemon.uuid) as? Mob },
    server: MinecraftServer? = entity?.server ?: vito.cobblebrain.currentServer
): Boolean {
    val pokeUuid = pokemon.uuid
    val entityUuid = entity?.uuid
    val hadRestCmd = CommandState.activeCommands[pokeUuid] in listOf("rest", "sit") ||
        (entityUuid != null && CommandState.activeCommands[entityUuid] in listOf("rest", "sit"))
    val hadRestState = sleepingState.containsKey(pokeUuid) ||
        restTicks.containsKey(pokeUuid) ||
        restHealTimer.containsKey(pokeUuid) ||
        activeCarpets.containsKey(pokeUuid) ||
        (entityUuid != null && (
            sleepingState.containsKey(entityUuid) ||
            restTicks.containsKey(entityUuid) ||
            restHealTimer.containsKey(entityUuid) ||
            activeCarpets.containsKey(entityUuid)
        ))

    if (!hadRestCmd && !hadRestState) return false

    val wasRestSleeping = (sleepingState.remove(pokeUuid) == true) ||
        (entityUuid != null && sleepingState.remove(entityUuid) == true)

    if (CommandState.activeCommands[pokeUuid] in listOf("rest", "sit")) {
        CommandState.activeCommands.remove(pokeUuid)
    }
    if (entityUuid != null && CommandState.activeCommands[entityUuid] in listOf("rest", "sit")) {
        CommandState.activeCommands.remove(entityUuid)
    }

    restTicks.remove(pokeUuid)
    restHealTimer.remove(pokeUuid)
    if (announcedStates[pokeUuid] == "rest") announcedStates.remove(pokeUuid)

    if (entityUuid != null) {
        restTicks.remove(entityUuid)
        restHealTimer.remove(entityUuid)
        if (announcedStates[entityUuid] == "rest") announcedStates.remove(entityUuid)
    }

    val srv = server ?: (entity?.level() as? ServerLevel)?.server ?: vito.cobblebrain.currentServer
    if (srv != null) {
        removeWoolCarpet(pokeUuid, srv)
        if (entityUuid != null) removeWoolCarpet(entityUuid, srv)
    } else {
        activeCarpets.remove(pokeUuid)
        if (entityUuid != null) activeCarpets.remove(entityUuid)
    }

    if (entity != null) {
        if (wasRestSleeping) {
            try {
                if (pokemon.status?.status?.name?.path?.lowercase() == "sleep") {
                    pokemon.status = null
                }
            } catch (_: Throwable) {}
            entity.pose = Pose.STANDING
            try {
                entity.stopSleeping()
            } catch (_: Throwable) {}
            if (entity is PokemonEntity) {
                CobblemonSleepBridge.clearNativeSleep(entity)
            }
        }
        (entity as? TamableAnimal)?.isOrderedToSit = false
        (entity as? TamableAnimal)?.isInSittingPose = false
        restoreFollowGoal(entity)
    }
    return true
}

fun wakeUpPokemon(pokemon: Mob, owner: ServerPlayer?, reason: String) {
    val pokemonId = pokemon.uuid
    val pokeEntity = pokemon as? PokemonEntity
    val wasSleeping = sleepingState.remove(pokemonId) == true ||
        (pokemon.pose == Pose.SLEEPING) ||
        (pokeEntity != null && CobblemonSleepBridge.isNativeSleeping(pokeEntity))

    // Complete pose & sitting state reset
    pokemon.pose = Pose.STANDING
    (pokemon as? TamableAnimal)?.isOrderedToSit = false
    (pokemon as? TamableAnimal)?.isInSittingPose = false
    restTicks.remove(pokemonId)
    restHealTimer.remove(pokemonId)
    restoreFollowGoal(pokemon)

    try {
        pokemon.stopSleeping()
    } catch (_: Throwable) {}

    if (pokeEntity != null) {
        CobblemonSleepBridge.clearNativeSleep(pokeEntity)
    }

    sleepingState.remove(pokemonId)
    restTicks.remove(pokemonId)
    restHealTimer.remove(pokemonId)
    if (CommandState.activeCommands[pokemonId] in listOf("rest", "sit")) {
        CommandState.activeCommands.remove(pokemonId)
    }
    announcedStates.remove(pokemonId)

    if (wasSleeping) {
        pokeEntity?.pokemon?.status = null
        if (owner != null) {
            sendMessage(owner, "${pokemon.displayName?.string} woke up.", ChatFormatting.YELLOW)
        }
        RecentEventsSystem.recordEvent(
            pokemonId,
            RecentEventsSystem.WakeUpEvent(
                pokemonName = pokemon.displayName?.string ?: pokemon.name.string,
                reason = reason,
                timestamp = System.currentTimeMillis()
            )
        )
    }
}

val scoutState = mutableMapOf<UUID, String>()
val scoutTargetPos = mutableMapOf<UUID, BlockPos>()
val scoutScanTimer = mutableMapOf<UUID, Int>()
val scoutGlowItems = mutableMapOf<UUID, Int>()
val scoutHoverPos = mutableMapOf<UUID, BlockPos>()
val scoutFoundStructure = mutableMapOf<UUID, Pair<String, BlockPos>>()
val scoutSurfaceStructures = setOf(
    StructureTags.VILLAGE,
    StructureTags.SHIPWRECK,
    StructureTags.OCEAN_RUIN,
    StructureTags.ON_WOODLAND_EXPLORER_MAPS,
    StructureTags.ON_OCEAN_EXPLORER_MAPS
)
val scoutStructures = listOf(
    "Village" to StructureTags.VILLAGE,
    "Shipwreck" to StructureTags.SHIPWRECK,
    "Ocean Ruin" to StructureTags.OCEAN_RUIN,
    "Woodland Mansion" to StructureTags.ON_WOODLAND_EXPLORER_MAPS,
    "Ocean Monument" to StructureTags.ON_OCEAN_EXPLORER_MAPS
)

val teleportTargetPos =
    mutableMapOf<UUID, BlockPos>()

val teleportCooldown =
    mutableMapOf<UUID, Long>()

object PokemonCommands {
    var sendCooldowns: ((ServerPlayer, Long, Long, Long, Long, Long) -> Unit)? = null

    fun syncCooldowns(player: ServerPlayer) {
        val now = System.currentTimeMillis()
        val pUuid = player.uuid.toString()

        val buffCD = CobblebrainWorldSave.getPlayerCooldown(pUuid, "BuffCD")
        val repairCD = CobblebrainWorldSave.getPlayerCooldown(pUuid, "RepairCD")
        val shiftCD = CobblebrainWorldSave.getPlayerCooldown(pUuid, "ShiftCD")
        val debuffCD = CobblebrainWorldSave.getPlayerCooldown(pUuid, "DebuffCD")
        val teleportCD = CobblebrainWorldSave.getPlayerCooldown(pUuid, "TeleportCD")

        val bRem = if (buffCD > now) buffCD - now else 0L
        val rRem = if (repairCD > now) repairCD - now else 0L
        val sRem = if (shiftCD > now) shiftCD - now else 0L
        val dRem = if (debuffCD > now) debuffCD - now else 0L
        val tRem = if (teleportCD > now) teleportCD - now else 0L

        sendCooldowns?.invoke(player, bRem, rRem, sRem, dRem, tRem)
    }
}

// 1 april
val fireballCooldown = mutableMapOf<UUID, Int>()
val fireballState = mutableMapOf<UUID, String>()
val fireballWait = mutableMapOf<UUID, Int>()
val activeFireballs = mutableSetOf<UUID>()

val nukeTimer = mutableMapOf<UUID, Int>()
val nukeActive = mutableMapOf<UUID, Boolean>()

val psychicStandActive = mutableMapOf<UUID, Boolean>()
val psychicStandTimer = mutableMapOf<UUID, Int>()

val imaginaryActive = mutableMapOf<UUID, Boolean>()
val imaginaryTimer = mutableMapOf<UUID, Int>()
val imaginaryTarget = mutableMapOf<UUID, UUID>()
val imaginaryRunning = mutableSetOf<UUID>()

val finalJudgmentActive = mutableMapOf<UUID, Boolean>()
val finalJudgmentTimer = mutableMapOf<UUID, Int>()

val ssStyleActive = mutableMapOf<UUID, Boolean>()
val ssStyleTimer = mutableMapOf<UUID, Int>()
val ssStyleKills = mutableMapOf<UUID, Int>()
val ssStyleWave = mutableMapOf<UUID, Int>()
val ssStyleSpawnedMobs = mutableMapOf<UUID, MutableSet<UUID>>()
val ssStyleStarted = mutableMapOf<UUID, Boolean>()
val ssStyleLastReport = mutableMapOf<UUID, Int>()


private val announcedStates: MutableMap<UUID, String> = mutableMapOf()

enum class FoodTier {
    COMMON,
    UNCOMMON,
    RARE
}

object FoodExperienceSource : ExperienceSource

object CommandTickHandler {
    fun processActiveCommands(server: MinecraftServer) {
        // Ping movement is independent of any active command
        PingManager.tickPingMovement(server)
        GatheringActions.tick(server)

        server.allLevels.forEach { level ->
            handleNukeSystem(level)
            handleImaginaryTechnique(level)
            handlePsychicStand(level)
            handleFinalJudgment(level)
            handleSSStyle(level)
        }

        lightBlocks.keys
            .toList()
            .forEach { pokemonId ->

                val exists =
                    server.allLevels.any {
                        it.getEntity(pokemonId) != null
                    }

                if (!exists) {

                    val pos =
                        lightBlocks.remove(pokemonId)

                    if (pos != null) {

                        server.allLevels.forEach { level ->

                            if (
                                level.getBlockState(pos).block ==
                                Blocks.LIGHT
                            ) {

                                level.removeBlock(
                                    pos,
                                    false
                                )
                            }
                        }
                    }
                }
            }

        activeCarpets.keys
            .toList()
            .forEach { pokemonId ->
                val exists = server.allLevels.any { it.getEntity(pokemonId) != null }
                val currentAction = CommandState.activeCommands[pokemonId]
                if (!exists || (currentAction != "rest" && currentAction != "sit")) {
                    removeWoolCarpet(pokemonId, server)
                    restTicks.remove(pokemonId)
                    restHealTimer.remove(pokemonId)
                    sleepingState.remove(pokemonId)
                }
            }

        nightmareFearTimer.keys
            .toList()
            .forEach { uuid ->

                val mob =
                    server.allLevels
                        .firstNotNullOfOrNull {
                            it.getEntity(uuid)
                        } as? Mob
                        ?: run {

                            nightmareFearTimer.remove(uuid)
                            return@forEach
                        }

                val timer =
                    nightmareFearTimer[uuid] ?: 0

                if (timer <= 0) {

                    nightmareFearTimer.remove(uuid)

                } else {

                    nightmareFearTimer[uuid] =
                        timer - 1

                    val nearestPlayer =
                        server.playerList.players
                            .minByOrNull {
                                it.distanceTo(mob)
                            }
                            ?: return@forEach

                    val dx =
                        mob.x - nearestPlayer.x

                    val dz =
                        mob.z - nearestPlayer.z

                    val len =
                        sqrt(dx * dx + dz * dz)

                    if (len > 0.01) {

                        mob.navigation.moveTo(
                            mob.x + (dx / len) * 8.0,
                            mob.y,
                            mob.z + (dz / len) * 8.0,
                            1.2
                        )
                    }
                }
            }

        val toRemove = mutableListOf<UUID>()

        activeFireballs.forEach { id ->
            val entity = server.allLevels.firstNotNullOfOrNull { it.getEntity(id) }

            if (entity !is SmallFireball || !entity.isAlive) {
                toRemove.add(id)
                return@forEach
            }

            val level = entity.level() as ServerLevel
            val velocity = entity.deltaMovement.length()

            // Detect collision with entity
            val hitEntity = level.getEntitiesOfClass(
                LivingEntity::class.java,
                entity.boundingBox.inflate(0.3)
            ).any { it != entity.owner }

            // Impact condition
            if (hitEntity || velocity < 0.03) {

                level.explode(
                    entity.owner,
                    entity.x,
                    entity.y,
                    entity.z,
                    1.5f,
                    Level.ExplosionInteraction.TNT
                )

                entity.level().playSound(
                    null,
                    entity.blockPosition(),
                    SoundEvents.GENERIC_EXPLODE.value(),
                    SoundSource.HOSTILE,
                    0.8f,
                    1.0f
                )

                entity.discard()
                toRemove.add(id)
            }
        }

        toRemove.forEach { activeFireballs.remove(it) }

        CommandState.activeCommands.toMap().forEach { (pokemonId, action) ->
            val pokemon = server.allLevels.firstNotNullOfOrNull { it.getEntity(pokemonId) as? Mob }
            if (pokemon == null || pokemon.isRemoved || !pokemon.isAlive) {
                CommandState.activeCommands.remove(pokemonId)
                CommandState.activeTargets.remove(pokemonId)
                restTicks.remove(pokemonId)
                restHealTimer.remove(pokemonId)
                sleepingState.remove(pokemonId)
                announcedStates.remove(pokemonId)
                removeWoolCarpet(pokemonId, server)
                return@forEach
            }
            val level = pokemon.level() as ServerLevel
            val cobblemonPokemon = (pokemon as? PokemonEntity)?.pokemon ?: return@forEach
            val ownerUUID = cobblemonPokemon.getOwnerUUID()

            if (ownerUUID == null) {
                if (action == "hostile" && config.wildPokemonCanBeHostile) {
                    val targetId = CommandState.activeTargets[pokemonId]
                    val target = if (targetId != null) {
                        server.playerList.getPlayer(targetId) ?: server.allLevels.firstNotNullOfOrNull { it.getEntity(targetId) as? LivingEntity }
                    } else null

                    if (target == null || !target.isAlive || (target is ServerPlayer && (target.isCreative || target.isSpectator)) || pokemon.level() != target.level() || pokemon.distanceToSqr(target) > 32.0 * 32.0) {
                        exitAttackMode(pokemon)
                        CommandState.activeCommands.remove(pokemonId)
                        CommandState.activeTargets.remove(pokemonId)
                        return@forEach
                    }

                    enterAttackMode(pokemon)
                    pokemon.target = target
                    val atk = cobblemonPokemon.attack
                    val spd = cobblemonPokemon.speed
                    val scaledDamage = 2.0f + (atk * 0.03f)
                    val speed = 0.60 + (spd / 2.0) * 0.01
                    if (pokemon.navigation.isDone || server.tickCount % 6 == 0) {
                        pokemon.navigation.moveTo(target, speed)
                    }

                    val reach = (pokemon.bbWidth * 2.0f) + 1.5f
                    val inRange = pokemon.distanceToSqr(target) <= (reach * reach) && pokemon.hasLineOfSight(target)
                    val cd = attackCooldowns.getOrDefault(pokemonId, 0)
                    if (inRange && cd <= 0) {
                        val mult = config.hostileDamageMultiplier.coerceAtLeast(0.1f)
                        target.hurt(pokemon.damageSources().mobAttack(pokemon), scaledDamage * mult)
                        pokemon.swing(InteractionHand.MAIN_HAND)
                        attackCooldowns[pokemonId] = 10
                    } else {
                        attackCooldowns[pokemonId] = maxOf(0, cd - 1)
                    }
                } else {
                    exitAttackMode(pokemon)
                    CommandState.activeCommands.remove(pokemonId)
                    CommandState.activeTargets.remove(pokemonId)
                }
                return@forEach
            }

            val owner = server.playerList.getPlayer(ownerUUID) ?: return@forEach

            if ((action == "rest" || action == "sit") && isBattleBlockingRest(ownerUUID, pokemon)) {
                cancelRestForBattle(cobblemonPokemon, pokemon, server)
                return@forEach
            }

            val atk = cobblemonPokemon.attack
            val spd = cobblemonPokemon.speed
            val scaledDamage = 2.0f + (atk * 0.03f)
            val speed = 0.60 + (spd / 2.0) * 0.01

            // Record ActionEvent when a new action starts (announcedStates changed)
            val prevAnnounced = announcedStates[pokemonId]
            if (action != "idle" && action != "eat" && prevAnnounced != action) {
                val pokemonDisplayName = cobblemonPokemon.nickname?.string ?: cobblemonPokemon.species.name
                val trigger = RecentEventsSystem.commandSources[pokemonId] ?: RecentEventsSystem.CommandSource.HUD
                RecentEventsSystem.recordEvent(
                    cobblemonPokemon.uuid,
                    RecentEventsSystem.ActionEvent(
                        pokemonName = pokemonDisplayName,
                        action = action.uppercase(),
                        trigger = if (trigger == RecentEventsSystem.CommandSource.AI) "AI" else "Action HUD",
                        timestamp = System.currentTimeMillis()
                    )
                )
            }

            if (action != "song") {
                vito.cobblebrain.social.MusicManager.stopPerformanceFor(pokemonId)
            }

            if (action != "rest" && action != "sit") {
                if (sleepingState.containsKey(pokemonId) || pokemon.pose == Pose.SLEEPING || activeCarpets.containsKey(
                        pokemonId
                    )
                ) {
                    val actionFormatted =
                        action.lowercase().split(" ").joinToString(" ") { it.replaceFirstChar { c -> c.uppercase() } }
                    wakeUpPokemon(pokemon, owner, "the player used the $actionFormatted action.")
                    removeWoolCarpet(pokemonId, server)
                }
            } else {
                disableFollowGoal(pokemon)
                pokemon.navigation.stop()
                pokemon.deltaMovement = Vec3(0.0, pokemon.deltaMovement.y.coerceAtMost(0.0), 0.0)
            }

            when (action) {
                "excavate" -> {
                    if (!GatheringActions.isGathering(pokemon.uuid)) {
                        GatheringActions.startGatheringAction(pokemon, GatheringType.EXCAVATE, owner)
                    }
                }

                "build" -> {
                    disableFollowGoal(pokemon)
                    if (!GatheringActions.isGathering(pokemon.uuid)) {
                        GatheringActions.startGatheringAction(pokemon, GatheringType.BUILD, owner)
                    }
                }

                "song" -> {
                    vito.cobblebrain.social.MusicManager.startSongAction(pokemon, owner)
                }

                "demolish" -> {
                    if (!GatheringActions.isGathering(pokemon.uuid)) {
                        GatheringActions.startGatheringAction(pokemon, GatheringType.EXCAVATE, owner)
                    }
                }

                "grow" -> {
                    val primaryType = cobblemonPokemon.types.firstOrNull()?.name ?: "normal"
                    val pokemonId = pokemon.uuid

                    when (primaryType.lowercase()) {
                        "grass" -> {
                            if (announcedStates[pokemonId] != "grow") {
                                sendMessage(
                                    owner,
                                    "${pokemon.displayName?.string} is helping plants GROW.",
                                    ChatFormatting.YELLOW
                                )
                                announcedStates[pokemonId] = "grow"
                            }
                            val range = 5

                            val blocksAround = BlockPos.betweenClosed(
                                pokemon.blockX - range, pokemon.blockY - 1, pokemon.blockZ - range,
                                pokemon.blockX + range, pokemon.blockY + 1, pokemon.blockZ + range
                            )

                            val growCfg = config.actionSettings.grow

                            // Find closest target that can still grow
                            val targetPos = blocksAround
                                .map { it.immutable() }
                                .filter { pos ->
                                    val state = level.getBlockState(pos)
                                    val block = state.block
                                    val blockId = BuiltInRegistries.BLOCK.getKey(block)
                                    val isApricorn = blockId.namespace == "cobblemon" && blockId.path.contains("apricorn")
                                    when {
                                        isApricorn -> {
                                            if (!growCfg.allowApricorns) false
                                            else if (block is SaplingBlock) true
                                            else if (block is net.minecraft.world.level.block.BonemealableBlock) block.isValidBonemealTarget(level, pos, state)
                                            else false
                                        }
                                        block is net.minecraft.world.level.block.NetherWartBlock -> {
                                            growCfg.allowNetherWart &&
                                                state.getValue(net.minecraft.world.level.block.NetherWartBlock.AGE) <
                                                net.minecraft.world.level.block.NetherWartBlock.MAX_AGE
                                        }
                                        block is com.cobblemon.mod.common.block.BerryBlock -> {
                                            growCfg.allowCobblemonBerries &&
                                                block.isValidBonemealTarget(level, pos, state)
                                        }
                                        block is CropBlock -> !block.isMaxAge(state)
                                        block is SaplingBlock -> true
                                        else -> false
                                    }
                                }
                                .minByOrNull { pos -> pos.distManhattan(pokemon.blockPosition()) }

                            val cooldown = growCooldowns.getOrDefault(pokemonId, 0)

                            if (targetPos != null && cooldown <= 0) {
                                val state = level.getBlockState(targetPos)
                                val block = state.block
                                when {
                                    block is net.minecraft.world.level.block.NetherWartBlock -> {
                                        val age = state.getValue(net.minecraft.world.level.block.NetherWartBlock.AGE)
                                        if (age < net.minecraft.world.level.block.NetherWartBlock.MAX_AGE) {
                                            level.setBlock(
                                                targetPos,
                                                state.setValue(net.minecraft.world.level.block.NetherWartBlock.AGE, age + 1),
                                                2
                                            )
                                        }
                                    }
                                    block is SaplingBlock -> {
                                        block.advanceTree(level, targetPos, state, level.random)
                                    }
                                    block is net.minecraft.world.level.block.BonemealableBlock -> {
                                        block.performBonemeal(level, level.random, targetPos, state)
                                    }
                                }

                                // Apply cooldown configured in growIntervalTicks
                                growCooldowns[pokemonId] = config.actionSettings.grow.growIntervalTicks.coerceAtLeast(1)

                                // Light green particles
                                val option = DustParticleOptions(Vector3f(0.5f, 1.0f, 0.5f), 1.0f)
                                repeat(20) {
                                    val px = pokemon.x + (level.random.nextDouble() - 0.5) * 0.8
                                    val py = pokemon.y + level.random.nextDouble() * pokemon.bbHeight
                                    val pz = pokemon.z + (level.random.nextDouble() - 0.5) * 0.8
                                    level.sendParticles(option, px, py, pz, 1, 0.0, 0.0, 0.0, 0.0)
                                }

                                pokemon.swing(InteractionHand.MAIN_HAND)
                                level.playSound(
                                    null,
                                    targetPos,
                                    SoundEvents.BONE_MEAL_USE,
                                    SoundSource.BLOCKS,
                                    1.0f,
                                    1.0f
                                )
                            }

                            // Decrement cooldown
                            val current = growCooldowns.getOrDefault(pokemonId, 0)
                            if (current > 0) growCooldowns[pokemonId] = current - 1
                        }
                    }
                }


                "cook" -> {
                    val primaryType = cobblemonPokemon.types.firstOrNull()?.name ?: "normal"
                    val pokemonId = pokemon.uuid

                    when (primaryType.lowercase()) {
                        "fire" -> {
                            if (announcedStates[pokemonId] != "fire") {
                                sendMessage(
                                    owner,
                                    "${pokemon.displayName?.string} is ready to COOK or SMELT ores.",
                                    ChatFormatting.YELLOW
                                )
                                announcedStates[pokemonId] = "fire"
                            }
                            val range = 3.0
                            val items =
                                level.getEntitiesOfClass(ItemEntity::class.java, pokemon.boundingBox.inflate(range))
                            val recipeTypes =
                                listOf(RecipeType.SMELTING, RecipeType.SMOKING, RecipeType.CAMPFIRE_COOKING)

                            // Select closest cookable item
                            val target = items
                                .filter { entity ->
                                    val stack = entity.item
                                    if (stack.isEmpty) return@filter false
                                    val input = SingleRecipeInput(stack)
                                    // At least one valid recipe exists
                                    recipeTypes.any { type ->
                                        level.recipeManager.getRecipeFor(
                                            type,
                                            input,
                                            level
                                        ).isPresent
                                    }
                                }
                                .minByOrNull { it.distanceTo(pokemon) }

                            val cooldown = cookCooldown.getOrDefault(pokemonId, 0)

                            if (target != null && target.isAlive) {
                                // Only cook if cooldown <= 0
                                if (cooldown <= 0) {
                                    val stack = target.item
                                    val input = SingleRecipeInput(stack)

                                    // Get first applicable recipe
                                    val recipeOpt = recipeTypes.firstNotNullOfOrNull { type ->
                                        level.recipeManager.getRecipeFor(
                                            type,
                                            input,
                                            level
                                        ).orElse(null)
                                    }

                                    if (recipeOpt != null) {
                                        val recipe = recipeOpt.value()
                                        val result = recipe.getResultItem(level.registryAccess()).copy()
                                        if (!result.isEmpty) {
                                            // Cook whole item stack (one entity at a time)
                                            result.count = stack.count
                                            target.item = result

                                            // Cooldown per Pokémon (configured via cooldownTicks)
                                            cookCooldown[pokemonId] =
                                                config.actionSettings.cook.cooldownTicks.coerceAtLeast(1)

                                            // Flame particles
                                            repeat(20) {
                                                val dx = (level.random.nextDouble() - 0.5) * 2 * range
                                                val dz = (level.random.nextDouble() - 0.5) * 2 * range
                                                if (dx * dx + dz * dz <= range * range) {
                                                    val px = pokemon.x + dx
                                                    val py =
                                                        pokemon.y + level.random.nextDouble() * pokemon.bbHeight
                                                    val pz = pokemon.z + dz
                                                    level.sendParticles(
                                                        ParticleTypes.FLAME,
                                                        px,
                                                        py,
                                                        pz,
                                                        1,
                                                        0.0,
                                                        0.0,
                                                        0.0,
                                                        0.0
                                                    )
                                                }
                                            }

                                            pokemon.swing(InteractionHand.MAIN_HAND)
                                            level.playSound(
                                                null,
                                                target.blockPosition(),
                                                SoundEvents.FURNACE_FIRE_CRACKLE,
                                                SoundSource.BLOCKS,
                                                1.0f,
                                                1.0f
                                            )

                                            // Chance to turn one item into coal
                                            val charcoalChance =
                                                (config.actionSettings.cook.charcoalChancePercent / 100.0f).coerceIn(
                                                    0.0f,
                                                    1.0f
                                                )
                                            if (level.random.nextFloat() < charcoalChance && !target.item.isEmpty) {
                                                val stack = target.item
                                                stack.shrink(1)
                                                val coal = ItemStack(Items.COAL, 1)

                                                if (stack.isEmpty) {
                                                    target.item = coal
                                                } else {
                                                    level.addFreshEntity(
                                                        ItemEntity(
                                                            level,
                                                            target.x,
                                                            target.y,
                                                            target.z,
                                                            coal
                                                        )
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }

                            // Decrement cooldown
                            val current = cookCooldown.getOrDefault(pokemonId, 0)
                            if (current > 0) cookCooldown[pokemonId] = current - 1
                        }
                    }
                }

                "attack" -> {
                    // If Pokémon is in battle, ignore command
                    val ownerUUID = pokemon.ownerUUID
                    if (announcedStates[pokemonId] != "attack") {
                        sendMessage(
                            owner,
                            "${pokemon.displayName?.string} is trying to ATTACK a target...",
                            ChatFormatting.RED
                        )
                        announcedStates[pokemonId] = "attack"
                    }
                    BattleRegistry.getBattleByParticipatingPlayerId(ownerUUID ?: return@forEach)?.let {
                        // If reached, owner is in battle
                        CommandState.activeCommands[pokemonId] = "idle"
                        return@forEach
                    }

                    enterAttackMode(pokemon)

                    val target = CommandState.activeTargets[pokemonId]?.let { level.getEntity(it) as? LivingEntity }
                    val finalTarget = if (target != null && target.isAlive) {
                        target
                    } else {
                        findClosestNonPlayerLiving(level, pokemon)?.also {
                            CommandState.activeTargets[pokemonId] = it.uuid
                        }
                    }

                    if (finalTarget == null || !finalTarget.isAlive || !isEnemy(pokemon, finalTarget)) {
                        exitAttackMode(pokemon)
                        sendMessage(
                            owner, "${pokemon.displayName?.string} stopped ATTACKING...",
                            ChatFormatting.RED
                        )
                        CommandState.activeTargets.remove(pokemonId)
                        CommandState.activeCommands[pokemonId] = "idle"
                        return@forEach
                    }

                    pokemon.target = finalTarget
                    if (pokemon.navigation.isDone || server.tickCount % 6 == 0) {
                        pokemon.navigation.moveTo(finalTarget, speed)
                    }

                    val reach = (pokemon.bbWidth * 2.0f) + 1.5f
                    val inRange = pokemon.distanceToSqr(finalTarget) <= (reach * reach) &&
                            pokemon.hasLineOfSight(finalTarget)

                    val cd = attackCooldowns.getOrDefault(pokemonId, 0)
                    if (inRange && cd <= 0) {
                        val mult = config.actionSettings.attack.damageMultiplier.coerceAtLeast(0.1).toFloat()
                        finalTarget.hurt(pokemon.damageSources().mobAttack(pokemon), scaledDamage * mult)
                        pokemon.swing(InteractionHand.MAIN_HAND)
                        attackCooldowns[pokemonId] = 10
                    } else {
                        attackCooldowns[pokemonId] = maxOf(0, cd - 1)
                    }
                }

                "protect" -> {
                    enterAttackMode(pokemon)
                    if (announcedStates[pokemonId] != "protect") {
                        sendMessage(
                            owner,
                            "${pokemon.displayName?.string} is PROTECTING you against mobs.",
                            ChatFormatting.BLUE
                        )
                        announcedStates[pokemonId] = "protect"
                    }

                    val ownerUUID = pokemon.ownerUUID ?: return@forEach
                    val owner = level.server.playerList.getPlayer(ownerUUID) ?: return@forEach

                    val attacker = owner.lastHurtByMob
                    val victim = owner.lastHurtMob

                    val pursuer =
                        level.getEntitiesOfClass(Mob::class.java, owner.boundingBox.inflate(16.0)) { mob ->
                            mob.isAlive && mob.target == owner && mob !is PokemonEntity
                        }.minByOrNull { it.distanceTo(owner) }

                    val hostile = when {
                        attacker != null && attacker.isAlive -> attacker
                        victim != null && victim.isAlive -> victim
                        pursuer != null && pursuer.isAlive -> pursuer
                        else -> findClosestMonster(level, owner)
                    }

                    val finalTarget = if (hostile != null && hostile.isAlive && isEnemy(pokemon, hostile)) {
                        hostile.also { CommandState.activeTargets[pokemonId] = it.uuid }
                    } else null

                    if (finalTarget == null) {
                        if (pokemon.navigation.isDone || server.tickCount % 6 == 0) {
                            pokemon.navigation.moveTo(owner, speed)
                        }
                        safeClearTarget(pokemon)

                        val idleTicks = chaseCooldown.getOrDefault(pokemonId, 0)
                        if (idleTicks > 1500) {
                            exitAttackMode(pokemon)
                            sendMessage(
                                owner, "${pokemon.displayName?.string} stopped PROTECTING...",
                                ChatFormatting.RED
                            )
                            CommandState.activeTargets.remove(pokemonId)
                            CommandState.activeCommands[pokemonId] = "idle"
                            chaseCooldown[pokemonId] = 0
                        } else {
                            chaseCooldown[pokemonId] = idleTicks + 1
                        }
                        return@forEach
                    }

                    pokemon.target = finalTarget
                    if (pokemon.navigation.isDone || server.tickCount % 6 == 0) {
                        pokemon.navigation.moveTo(finalTarget, speed)
                    }

                    val reach = (pokemon.bbWidth * 2.0f) + 1.5f
                    val inRange = pokemon.distanceToSqr(finalTarget) <= (reach * reach) &&
                            pokemon.hasLineOfSight(finalTarget)

                    val cd = attackCooldowns.getOrDefault(pokemonId, 0)
                    if (inRange && cd <= 0) {
                        val mult = config.actionSettings.protect.damageMultiplier.coerceAtLeast(0.1).toFloat()
                        finalTarget.hurt(pokemon.damageSources().mobAttack(pokemon), scaledDamage * mult)
                        pokemon.swing(InteractionHand.MAIN_HAND)
                        attackCooldowns[pokemonId] = 10
                    } else {
                        attackCooldowns[pokemonId] = maxOf(0, cd - 1)
                    }
                }

                "eat" -> {
                    val box = pokemon.boundingBox.inflate(8.0)
                    val items = level.getEntitiesOfClass(ItemEntity::class.java, box)
                    val onlyPlayerDropped = config.actionSettings.eat.onlyPlayerDropped
                    val foodItem = items
                        .filter { entity ->
                            if (onlyPlayerDropped && entity.owner !is ServerPlayer) return@filter false
                            val stack = entity.item
                            val id = BuiltInRegistries.ITEM.getKey(stack.item)

                            stack.get(DataComponents.FOOD) != null ||
                                    (id.namespace == "cobblemon" &&
                                            (id.path.contains("berry") || id.path.contains("malasada")
                                                    || id.path.contains("candy") || id.path.contains("sweet")
                                                    || id.path.contains("casteliacone") || id.path.contains("candied")
                                                    || id.path.contains("apple") || id.path.contains("cookie")))
                        }
                        .minByOrNull { it.distanceTo(pokemon) }

                    val bite = biteCooldown.getOrDefault(pokemonId, 0)
                    val idle = eatIdleTimer.getOrDefault(pokemonId, 0)

                    if (announcedStates[pokemonId] != "eat") {
                        sendMessage(
                            owner,
                            "${pokemon.displayName?.string} wants to EAT...",
                            ChatFormatting.YELLOW
                        )
                        announcedStates[pokemonId] = "eat"
                    }

                    if (foodItem != null && foodItem.isAlive) {
                        val stack = foodItem.item
                        val id = BuiltInRegistries.ITEM.getKey(stack.item)
                        pokemon.navigation.moveTo(foodItem, 1.0)
                        if (pokemon.distanceTo(foodItem) < 2.0f && bite <= 0) {
                            val stack = foodItem.item
                            val id = BuiltInRegistries.ITEM.getKey(stack.item)
                            val p = pokemon.pokemon

                            // Check if item is a Cobblemon Berry (Namespace AND name)
                            val isBerry =
                                id.namespace == "cobblemon" && (id.path.contains("berry") || id.path.contains("berries"))

                            // Failsafe: If full and NOT a berry, don't eat
                            if (p.currentFullness >= p.getMaxFullness() && !isBerry) {
                                sendMessage(
                                    owner,
                                    "${pokemon.displayName?.string} is full, it will only eat berries for now! (${p.currentFullness}/${p.getMaxFullness()})",
                                    ChatFormatting.RED
                                )
                                biteCooldown[pokemonId] = 100 // Prevent spam
                                return@forEach
                            }

                            val foodComponent = stack.get(DataComponents.FOOD)

                            stack.item.eatingSound?.let { sound ->
                                level.playSound(
                                    null,
                                    pokemon.blockPosition(),
                                    sound,
                                    SoundSource.NEUTRAL,
                                    1.0f,
                                    1.0f
                                )
                            }

                            if (foodComponent != null) {
                                val tier = determineFoodTier(stack.item)
                                applyFoodEffects(pokemon, foodComponent, tier, stack.item)
                            } else if (id.namespace == "cobblemon") {
                                applyCobblemonBerryEffects(pokemon, stack)
                            }

                            val itemName = id.path.replace("_", " ")
                            // Determine item source using public owner API
                            val ownerUuidForEat = cobblemonPokemon.getOwnerUUID()
                            val throwerUuid = (foodItem.owner as? ServerPlayer)?.uuid
                            val eatSource = when {
                                throwerUuid != null && throwerUuid == ownerUuidForEat -> "its owner"
                                throwerUuid != null && server.playerList.getPlayer(throwerUuid) != null -> "another player"
                                foodItem.owner != null && foodItem.owner !is ServerPlayer -> "an entity"
                                else -> "the world"
                            }
                            val eatTrigger =
                                RecentEventsSystem.commandSources[pokemonId] ?: RecentEventsSystem.CommandSource.HUD
                            val pokemonDisplayNameEat =
                                cobblemonPokemon.nickname?.string ?: cobblemonPokemon.species.name
                            RecentEventsSystem.recordEvent(
                                cobblemonPokemon.uuid,
                                RecentEventsSystem.EatEvent(
                                    pokemonName = pokemonDisplayNameEat,
                                    itemName = itemName,
                                    source = eatSource,
                                    trigger = if (eatTrigger == RecentEventsSystem.CommandSource.AI) "AI" else "Action HUD",
                                    timestamp = System.currentTimeMillis()
                                )
                            )

                            stack.shrink(1)
                            if (stack.isEmpty) {
                                foodItem.discard()
                            }
                            biteCooldown[pokemonId] = 10
                        }
                        eatIdleTimer[pokemonId] = 0

                    } else {
                        if (idle > 180) {
                            CommandState.activeCommands[pokemonId] = "idle"
                            eatIdleTimer[pokemonId] = 0
                        } else {
                            eatIdleTimer[pokemonId] = idle + 1
                        }
                    }

                    val currentBite = biteCooldown.getOrDefault(pokemonId, 0)
                    if (currentBite > 0) {
                        biteCooldown[pokemonId] = currentBite - 1
                    }
                }

                "rest", "sit" -> {
                    disableFollowGoal(pokemon)
                    pokemon.navigation.stop()
                    pokemon.deltaMovement = Vec3(0.0, pokemon.deltaMovement.y.coerceAtMost(0.0), 0.0)
                    pokemon.isAggressive = false
                    safeClearTarget(pokemon)
                    CommandState.clearPokemonIrritation(pokemon.uuid)
                    CommandState.clearPhysicalAttack(pokemon.uuid)

                    val restDuration = (restTicks[pokemonId] ?: 0) + 1
                    restTicks[pokemonId] = restDuration

                    val shouldSleepNow = level.isNight && restDuration >= 300

                    if (shouldSleepNow) {
                        pokemon.pose = Pose.SLEEPING
                        sleepingState[pokemonId] = true
                        if (cobblemonPokemon.status == null) {
                            try {
                                val sleepStatus = com.cobblemon.mod.common.api.pokemon.status.Statuses.SLEEP
                                cobblemonPokemon.status = com.cobblemon.mod.common.pokemon.status.PersistentStatusContainer(sleepStatus, 999999)
                            } catch (_: Throwable) {}
                        }
                    } else {
                        if (sleepingState.remove(pokemonId) == true) {
                            pokemon.pose = Pose.STANDING
                            try {
                                if (cobblemonPokemon.status?.status?.name?.path?.lowercase() == "sleep") {
                                    cobblemonPokemon.status = null
                                }
                            } catch (_: Throwable) {}
                        }
                    }

                    if (config.actionSettings.rest.spawnCarpet) {
                        val primaryType = cobblemonPokemon.primaryType.name.lowercase()
                        updateWoolCarpet(pokemon, primaryType)
                    } else {
                        removeWoolCarpet(pokemonId, level.server)
                    }

                    if (announcedStates[pokemonId] != "rest") {
                        sendMessage(
                            owner,
                            "${pokemon.displayName?.string} is RESTING.",
                            ChatFormatting.YELLOW
                        )
                        announcedStates[pokemonId] = "rest"
                    }

                    // Slow HP regen (every 20 ticks = 1 sec)
                    val healTick = (restHealTimer[pokemonId] ?: 0) + 1
                    if (healTick >= 20) {
                        restHealTimer[pokemonId] = 0
                        val healAmount = config.actionSettings.rest.healAmount
                        if (healAmount > 0) {
                            if (cobblemonPokemon.currentHealth < cobblemonPokemon.maxHealth) {
                                cobblemonPokemon.currentHealth =
                                    (cobblemonPokemon.currentHealth + healAmount).coerceAtMost(cobblemonPokemon.maxHealth)
                            }
                            if (pokemon.health < pokemon.maxHealth) {
                                pokemon.heal(healAmount.toFloat())
                            }
                        }
                    } else {
                        restHealTimer[pokemonId] = healTick
                    }
                }

                "debuff enemy", "debuff", "debuff_enemy" -> {
                    if (announcedStates[pokemonId] != "debuff") {
                        sendMessage(
                            owner,
                            "${pokemon.displayName?.string} is attempting to use DEBUFF on a target.",
                            ChatFormatting.RED
                        )
                        announcedStates[pokemonId] = "debuff"
                    }
                    enterAttackMode(pokemon)

                    val target = CommandState.activeTargets[pokemonId]?.let { level.getEntity(it) as? LivingEntity }
                    val finalTarget = if (target != null && target.isAlive) {
                        target
                    } else {
                        findClosestNonPlayerLiving(level, pokemon)?.also {
                            CommandState.activeTargets[pokemonId] = it.uuid
                        }
                    }

                    val now = System.currentTimeMillis()
                    val lastDebuffEnd = CobblebrainWorldSave.getPlayerCooldown(owner.uuid.toString(), "DebuffCD")
                    val debuffDuration = 60000L

                    // Allow 2-second grace period for rest of team
                    if (now < lastDebuffEnd && (lastDebuffEnd - now) < (debuffDuration - 2000)) {
                        CommandState.activeCommands[pokemonId] = "idle"
                        return@forEach
                    }

                    if (finalTarget == null || !finalTarget.isAlive || !isEnemy(pokemon, finalTarget)) {
                        exitAttackMode(pokemon)
                        sendMessage(
                            owner, "${pokemon.displayName?.string} found no target.",
                            ChatFormatting.RED
                        )
                        CommandState.activeTargets.remove(pokemonId)
                        CommandState.activeCommands[pokemonId] = "idle"
                        return@forEach
                    }

                    pokemon.target = finalTarget
                    pokemon.navigation.moveTo(finalTarget, speed)

                    val reach = (pokemon.bbWidth * 2.0f) + 1.5f
                    val inRange = pokemon.distanceToSqr(finalTarget) <= (reach * reach) &&
                            pokemon.hasLineOfSight(finalTarget)

                    if (inRange) {
                        val primaryType = cobblemonPokemon.types.firstOrNull()?.name?.lowercase() ?: "normal"

                        val effectHolder: Holder<MobEffect> = when (primaryType) {
                            "grass" -> MobEffects.POISON
                            "poison" -> MobEffects.POISON
                            "fire" -> MobEffects.WITHER
                            "water" -> MobEffects.MOVEMENT_SLOWDOWN
                            "electric" -> MobEffects.GLOWING
                            "ice" -> MobEffects.MOVEMENT_SLOWDOWN
                            "fighting" -> MobEffects.WEAKNESS
                            "ground" -> MobEffects.MOVEMENT_SLOWDOWN
                            "flying" -> MobEffects.LEVITATION
                            "psychic" -> MobEffects.LEVITATION
                            "bug" -> MobEffects.MOVEMENT_SLOWDOWN
                            "rock" -> MobEffects.MOVEMENT_SLOWDOWN
                            "ghost" -> MobEffects.WITHER
                            "dragon" -> MobEffects.WEAKNESS
                            "dark" -> MobEffects.WITHER
                            "steel" -> MobEffects.MOVEMENT_SLOWDOWN
                            "fairy" -> MobEffects.WEAKNESS
                            "normal" -> MobEffects.WEAKNESS
                            else -> MobEffects.WEAKNESS
                        }

                        val effectName =
                            BuiltInRegistries.MOB_EFFECT.getKey(effectHolder.value())?.path?.uppercase()

                        val debuffDur = config.actionSettings.debuffEnemy.durationSeconds.coerceAtLeast(1) * 20
                        val debuffAmp = (config.actionSettings.debuffEnemy.effectLevel - 1).coerceAtLeast(0)
                        finalTarget.addEffect(MobEffectInstance(effectHolder, debuffDur, debuffAmp))
                        pokemon.swing(InteractionHand.MAIN_HAND)

                        sendMessage(
                            owner,
                            "${pokemon.displayName?.string} gave $effectName to the mob.",
                            ChatFormatting.RED
                        )

                        // Apply 1-minute cooldown
                        CobblebrainWorldSave.setPlayerCooldown(owner.uuid.toString(), "DebuffCD", now + 60000)
                        PokemonCommands.syncCooldowns(owner)

                        // Return to idle
                        exitAttackMode(pokemon)
                        CommandState.activeCommands[pokemonId] = "idle"
                    }
                }

                "buff" -> {
                    val primaryType = cobblemonPokemon.types.firstOrNull()?.name ?: "normal"
                    val pokemonId = pokemon.uuid

                    val now = System.currentTimeMillis()
                    val lastBuffEnd = CobblebrainWorldSave.getPlayerCooldown(owner.uuid.toString(), "BuffCD")
                    val buffDuration = 150000L

                    // Allow 2-second grace period for rest of team
                    if (now < lastBuffEnd && (lastBuffEnd - now) < (buffDuration - 2000)) {
                        if (announcedStates[pokemonId] == "buff") {
                            sendMessage(owner, "${pokemon.displayName?.string} is recharging BUFF...", ChatFormatting.GOLD)
                        }
                        CommandState.activeCommands[pokemonId] = "idle"
                        return@forEach
                    }

                    val effectHolder: Holder<MobEffect> = when (primaryType.lowercase()) {
                        "grass" -> MobEffects.REGENERATION
                        "fire" -> MobEffects.FIRE_RESISTANCE
                        "water" -> MobEffects.WATER_BREATHING
                        "electric" -> MobEffects.MOVEMENT_SPEED
                        "ice" -> MobEffects.DAMAGE_RESISTANCE
                        "fighting" -> MobEffects.DAMAGE_BOOST
                        "poison" -> MobEffects.NIGHT_VISION
                        "ground" -> MobEffects.DIG_SPEED
                        "flying" -> MobEffects.SLOW_FALLING
                        "psychic" -> MobEffects.SLOW_FALLING
                        "bug" -> MobEffects.JUMP
                        "rock" -> MobEffects.DAMAGE_RESISTANCE
                        "ghost" -> MobEffects.INVISIBILITY
                        "dragon" -> MobEffects.DAMAGE_BOOST
                        "dark" -> MobEffects.NIGHT_VISION
                        "steel" -> MobEffects.DAMAGE_RESISTANCE
                        "fairy" -> MobEffects.LUCK
                        "normal" -> MobEffects.HEALTH_BOOST
                        else -> MobEffects.REGENERATION
                    }

                    val effectName = BuiltInRegistries.MOB_EFFECT.getKey(effectHolder.value())?.path?.uppercase()

                    val buffDur = config.actionSettings.buff.durationSeconds.coerceAtLeast(1) * 20
                    val buffAmp = (config.actionSettings.buff.effectLevel - 1).coerceAtLeast(0)
                    owner.addEffect(MobEffectInstance(effectHolder, buffDur, buffAmp))
                    CobblebrainWorldSave.setPlayerCooldown(owner.uuid.toString(), "BuffCD", now + 150000) // 2:30 = 150s
                    PokemonCommands.syncCooldowns(owner)
                    
                    sendMessage(owner, "${pokemon.displayName?.string} gave you $effectName", ChatFormatting.GREEN)
                    CommandState.activeCommands[pokemonId] = "idle"
                }

                "idle" -> {
                    exitAttackMode(pokemon)
                    restoreFollowGoal(pokemon)
                    CommandState.activeTargets.remove(pokemonId)
                    announcedStates.remove(pokemonId)
                    chaseCooldown[pokemonId] = 0
                    pokemon.isInvulnerable = false
                    CommandState.activeCommands.remove(pokemonId)
                }

                "repair" -> {
                    val primaryType = cobblemonPokemon.types.firstOrNull()?.name ?: "normal"
                    val pokemonId = pokemon.uuid

                    when (primaryType.lowercase()) {
                        "steel" -> {
                            val now = System.currentTimeMillis()
                            val lastRepairEnd = CobblebrainWorldSave.getPlayerCooldown(owner.uuid.toString(), "RepairCD")
                            val repairDuration = config.actionSettings.repair.cooldownTicks * 50L

                            // 2s grace window
                            if (now < lastRepairEnd && (lastRepairEnd - now) < (repairDuration - 2000)) {
                                if (CommandState.activeCommands[pokemonId] == "repair") {
                                    sendMessage(
                                        owner,
                                        "${pokemon.displayName?.string} is recharging REPAIR...",
                                        ChatFormatting.GOLD
                                    )
                                }
                                CommandState.activeCommands[pokemonId] = "idle"
                                return@forEach
                            }

                            if (announcedStates[pokemonId] != "repair") {
                                sendMessage(
                                    owner,
                                    "${pokemon.displayName?.string} is attempting to REPAIR tools.",
                                    ChatFormatting.YELLOW
                                )
                                announcedStates[pokemonId] = "repair"
                            }

                            val range = 3.0
                            val items =
                                level.getEntitiesOfClass(ItemEntity::class.java, pokemon.boundingBox.inflate(range))
                            val target = items.firstOrNull { it.item.isDamageableItem }

                            if (target != null) {
                                val stack = target.item
                                val maxDur = stack.maxDamage
                                val minDamageAllowed = maxDur - (maxDur * config.actionSettings.repair.maxRepairPercent.coerceIn(1, 100) / 100)
                                stack.damageValue = (stack.damageValue - 60).coerceAtLeast(minDamageAllowed)
                                CobblebrainWorldSave.setPlayerCooldown(owner.uuid.toString(), "RepairCD", now + repairDuration)
                                PokemonCommands.syncCooldowns(owner)

                                pokemon.swing(InteractionHand.MAIN_HAND)
                                level.playSound(
                                    null,
                                    target.blockPosition(),
                                    SoundEvents.ANVIL_USE,
                                    SoundSource.BLOCKS,
                                    1.0f,
                                    1.0f
                                )

                                sendMessage(
                                    owner,
                                    "${pokemon.displayName?.string} REPAIRED your dropped weapon a bit!",
                                    ChatFormatting.GREEN
                                )
                                CommandState.activeCommands[pokemonId] = "idle"
                            }
                        }
                    }
                }

                "shift" -> {
                    val ownerUUID = pokemon.ownerUUID ?: return@forEach
                    val owner = level.server.playerList.getPlayer(ownerUUID) ?: return@forEach
                    val primaryType = cobblemonPokemon.types.firstOrNull()?.name ?: "normal"

                    when (primaryType.lowercase()) {
                        "ghost" -> {
                            val now = System.currentTimeMillis()
                            val lastShiftEnd = CobblebrainWorldSave.getPlayerCooldown(owner.uuid.toString(), "ShiftCD")
                            val shiftDuration = config.actionSettings.shift.cooldownSeconds * 1000L

                            // 2s grace window
                            if (now < lastShiftEnd && (lastShiftEnd - now) < (shiftDuration - 2000)) {
                                if (announcedStates[pokemonId] == "shift") {
                                    sendMessage(owner, "${pokemon.displayName?.string} is recharging SHIFT...", ChatFormatting.GOLD)
                                }
                                CommandState.activeCommands[pokemonId] = "idle"
                                return@forEach
                            }

                            val invis = owner.hasEffect(MobEffects.INVISIBILITY)
                            val jump = owner.hasEffect(MobEffects.JUMP)
                            val slowFall = owner.hasEffect(MobEffects.SLOW_FALLING)
                            val speed = owner.hasEffect(MobEffects.MOVEMENT_SPEED)

                            // Only play sound if none of the effects were already active
                            if (!invis && !jump && !slowFall && !speed) {
                                level.playSound(
                                    null,
                                    pokemon.blockPosition(),
                                    SoundEvents.PORTAL_TRAVEL,
                                    SoundSource.PLAYERS,
                                    1.0f,
                                    1.0f
                                )
                            }

                            // Apply/refresh effects (configured via shiftDurationSeconds and effectLevel)
                            val duration = config.actionSettings.shift.shiftDurationSeconds.coerceAtLeast(1) * 20
                            val amp = (config.actionSettings.shift.effectLevel - 1).coerceAtLeast(0)
                            owner.addEffect(MobEffectInstance(MobEffects.INVISIBILITY, duration, amp))
                            owner.addEffect(MobEffectInstance(MobEffects.JUMP, duration, amp + 2))
                            owner.addEffect(MobEffectInstance(MobEffects.SLOW_FALLING, duration, amp))
                            owner.addEffect(MobEffectInstance(MobEffects.WEAKNESS, duration, amp + 2))
                            owner.addEffect(MobEffectInstance(MobEffects.MOVEMENT_SPEED, duration, amp + 2))

                            pokemon.swing(InteractionHand.MAIN_HAND)
                            CobblebrainWorldSave.setPlayerCooldown(owner.uuid.toString(), "ShiftCD", now + shiftDuration)
                            PokemonCommands.syncCooldowns(owner)

                            if (announcedStates[pokemonId] != "shift") {
                                sendMessage(
                                    owner,
                                    "${pokemon.displayName?.string} used SHIFT",
                                    ChatFormatting.BLUE
                                )
                                announcedStates[pokemonId] = "shift"
                            }
                            CommandState.activeCommands[pokemonId] = "idle"
                        }
                    }
                }

                "fish" -> {

                    val primaryType =
                        cobblemonPokemon.types.firstOrNull()?.name ?: "normal"

                    val pokemonId = pokemon.uuid

                    when(primaryType.lowercase()) {

                        "water" -> {

                            if (announcedStates[pokemonId] != "fish") {

                                sendMessage(
                                    owner,
                                    "${pokemon.displayName?.string} is looking for fish.",
                                    ChatFormatting.AQUA
                                )

                                announcedStates[pokemonId] = "fish"
                            }

                            val state =
                                fishState.getOrDefault(
                                    pokemonId,
                                    "search_water"
                                )

                            println(
                                "${pokemon.displayName?.string} -> $state"
                            )

                            when(state) {

                                "search_water" -> {

                                    val spot =
                                        findFishingSpot(
                                            level,
                                            pokemon.blockPosition(),
                                            16
                                        )

                                    if (spot != null) {

                                        fishTargetWater[pokemonId] =
                                            spot.pos

                                        fishDeepSpot[pokemonId] =
                                            spot.deep

                                        fishState[pokemonId] =
                                            "go_water"

                                    } else {

                                        pokemon.navigation.moveTo(
                                            owner,
                                            1.0
                                        )
                                    }
                                }

                                "go_water" -> {
                                    suspendFollowGoal(pokemon)

                                    val water =
                                        fishTargetWater[pokemonId]

                                    if (water == null) {

                                        fishState[pokemonId] =
                                            "search_water"

                                        return@forEach
                                    }

                                    pokemon.navigation.moveTo(
                                        water.x + 0.5,
                                        water.y.toDouble(),
                                        water.z + 0.5,
                                        1.0
                                    )

                                    val nearWater =
                                        BlockPos.betweenClosed(
                                            pokemon.blockPosition().offset(-1, -1, -1),
                                            pokemon.blockPosition().offset(1, 1, 1)
                                        ).any {
                                            level.getBlockState(it)
                                                .fluidState
                                                .isSource
                                        }

                                    if (nearWater) {

                                        fishTimer[pokemonId] =
                                            140 + level.random.nextInt(41)

                                        fishMoveTimer[pokemonId] = 0

                                        fishState[pokemonId] =
                                            "fishing"
                                    }
                                }

                                "fishing" -> {

                                    val timer =
                                        fishTimer.getOrDefault(
                                            pokemonId,
                                            0
                                        )

                                    if (timer <= 0) {

                                        fishLoot[pokemonId] =
                                            generateFishingLoot(
                                                level,
                                                pokemon,
                                                fishDeepSpot.getOrDefault(
                                                    pokemonId,
                                                    false
                                                )
                                            )

                                        fishState[pokemonId] =
                                            "return_owner"

                                    } else {

                                        fishTimer[pokemonId] =
                                            timer - 1

                                        suspendFollowGoal(pokemon)

                                        val moveTimer =
                                            fishMoveTimer.getOrDefault(
                                                pokemonId,
                                                0
                                            )

                                        if (moveTimer <= 0) {

                                            val water =
                                                fishTargetWater[pokemonId]

                                            if (water != null) {

                                                repeat(10) {

                                                    val x =
                                                        water.x +
                                                                (level.random.nextDouble() - 0.5) * 4

                                                    val z =
                                                        water.z +
                                                                (level.random.nextDouble() - 0.5) * 4

                                                    val y =
                                                        water.y.toDouble() -
                                                                (1 + level.random.nextInt(3))

                                                    val targetPos = BlockPos(
                                                        x.toInt(),
                                                        y.toInt(),
                                                        z.toInt()
                                                    )

                                                    if (
                                                        level.getBlockState(targetPos)
                                                            .fluidState
                                                            .isSource
                                                    ) {

                                                        pokemon.navigation.moveTo(
                                                            x,
                                                            y,
                                                            z,
                                                            0.6
                                                        )

                                                        fishMoveTimer[pokemonId] =
                                                            8 + level.random.nextInt(5)

                                                        return@repeat
                                                    }
                                                }
                                            }

                                        } else {

                                            fishMoveTimer[pokemonId] =
                                                moveTimer - 1
                                        }

                                        level.sendParticles(
                                            ParticleTypes.SPLASH,
                                            pokemon.x,
                                            pokemon.y,
                                            pokemon.z,
                                            2,
                                            0.2,
                                            0.1,
                                            0.2,
                                            0.0
                                        )
                                    }
                                }

                                "return_owner" -> {

                                    pokemon.navigation.moveTo(
                                        owner,
                                        1.0
                                    )

                                    if (
                                        pokemon.distanceTo(owner)
                                        < 3.0
                                    ) {

                                        val loot =
                                            fishLoot[pokemonId]

                                        playFishingLootSound(
                                            level,
                                            pokemon,
                                            loot
                                        )

                                        if (
                                            loot != null &&
                                            !loot.isEmpty
                                        ) {

                                            val itemEntity = ItemEntity(
                                                level,
                                                pokemon.x,
                                                pokemon.y + 0.5,
                                                pokemon.z,
                                                loot.copy()
                                            )

                                            level.addFreshEntity(itemEntity)
                                        }

                                        fishLoot.remove(pokemonId)
                                        fishDeepSpot.remove(pokemonId)

                                        fishState[pokemonId] =
                                            "search_water"
                                    }
                                }
                            }
                        }
                    }
                }

                "nightmare" -> {

                    val primaryType =
                        cobblemonPokemon.types.firstOrNull()?.name ?: "normal"

                    if (primaryType.lowercase() != "dark") {

                        sendMessage(
                            owner,
                            "${pokemon.displayName?.string} cannot use NIGHTMARE.",
                            ChatFormatting.DARK_PURPLE
                        )

                        CommandState.activeCommands[pokemonId] = "idle"
                        return@forEach
                    }

                    val cooldown =
                        nightmareCooldown.getOrDefault(
                            pokemonId,
                            0
                        )

                    var duration =
                        nightmareDuration.getOrDefault(
                            pokemonId,
                            0
                        )

                    // Activate ability
                    if (duration <= 0) {
                        if (cooldown > 0) {

                            sendMessage(
                                owner,
                                "${pokemon.displayName?.string} is recharging NIGHTMARE...",
                                ChatFormatting.DARK_PURPLE
                            )

                            CommandState.activeCommands[pokemonId] =
                                "idle"

                            return@forEach
                        }

                        pokemon.isInvulnerable = true
                        level.playSound(
                            null,
                            pokemon.blockPosition(),
                            SoundEvents.ENDERMAN_STARE,
                            SoundSource.HOSTILE,
                            0.8f,
                            1.4f
                        )

                        val durTicks = config.actionSettings.nightmare.durationSeconds.coerceAtLeast(1) * 20
                        val cdTicks = config.actionSettings.nightmare.cooldownSeconds.coerceAtLeast(1) * 20
                        nightmareDuration[pokemonId] = durTicks
                        nightmareCooldown[pokemonId] = cdTicks

                        duration = durTicks

                        sendMessage(
                            owner,
                            "${pokemon.displayName?.string} unleashed a NIGHTMARE FIELD.",
                            ChatFormatting.DARK_PURPLE
                        )
                    }

                    nightmareDuration[pokemonId] =
                        duration - 1

                    if (cooldown > 0) {

                        nightmareCooldown[pokemonId] =
                            cooldown - 1
                    }

                    spawnNightmareParticles(
                        level,
                        pokemon
                    )

                    applyNightmareAura(
                        level,
                        pokemon
                    )

                    if (
                        nightmareDuration.getOrDefault(
                            pokemonId,
                            0
                        ) <= 0
                    ) {

                        announcedStates.remove(
                            pokemonId
                        )

                        CommandState.activeCommands[pokemonId] =
                            "idle"

                        pokemon.isInvulnerable = false
                    }
                }

                "light" -> {

                    val primaryType =
                        cobblemonPokemon.types.firstOrNull()?.name ?: "normal"

                    if (primaryType.lowercase() != "electric") {

                        sendMessage(
                            owner,
                            "${pokemon.displayName?.string} cannot use LIGHT.",
                            ChatFormatting.YELLOW
                        )

                        CommandState.activeCommands[pokemonId] = "idle"
                        return@forEach
                    }

                    val currentPos =
                        pokemon.blockPosition()

                    val oldPos =
                        lightBlocks[pokemonId]

                    if (
                        oldPos != null &&
                        oldPos != currentPos
                    ) {

                        if (
                            level.getBlockState(oldPos).block ==
                            Blocks.LIGHT
                        ) {

                            level.removeBlock(
                                oldPos,
                                false
                            )
                        }
                    }

                    if (
                        level.getBlockState(currentPos)
                            .isAir
                    ) {

                        val levelVal = config.actionSettings.light.lightIntensity.coerceIn(1, 15)
                        level.setBlockAndUpdate(
                            currentPos,
                            Blocks.LIGHT.defaultBlockState().setValue(net.minecraft.world.level.block.LightBlock.LEVEL, levelVal)
                        )

                        lightBlocks[pokemonId] =
                            currentPos
                    }

                    level.sendParticles(
                        ParticleTypes.ELECTRIC_SPARK,
                        pokemon.x,
                        pokemon.y + 0.5,
                        pokemon.z,
                        2,
                        0.3,
                        0.3,
                        0.3,
                        0.0
                    )
                }

                "scout" -> {
                    if (announcedStates[pokemonId] != "scout") {
                        sendMessage(
                            owner,
                            "${pokemon.displayName?.string} is SCOUTING the area.",
                            ChatFormatting.AQUA
                        )
                        announcedStates[pokemonId] = "scout"
                    }

                    when (
                        scoutState.getOrDefault(
                            pokemonId,
                            "takeoff"
                        )
                    ) {

                        "takeoff" -> {

                            if (
                                handleScoutTakeoff(
                                    pokemon,
                                    owner
                                )
                            ) {

                                scoutHoverPos[pokemonId] =
                                    pokemon.blockPosition()

                                scoutScanTimer[pokemonId] = 60

                                scoutState[pokemonId] =
                                    "scan"
                            }
                        }

                        "scan" -> {

                            suspendFollowGoal(pokemon)

                            val hoverPos =
                                scoutHoverPos[pokemonId]
                                    ?: pokemon.blockPosition().also {
                                        scoutHoverPos[pokemonId] = it
                                    }

                            pokemon.navigation.moveTo(
                                hoverPos.x + 0.5,
                                hoverPos.y.toDouble(),
                                hoverPos.z + 0.5,
                                1.0
                            )

                            val timer =
                                scoutScanTimer.getOrDefault(
                                    pokemonId,
                                    0
                                )

                            if (timer <= 0) {

                                handleScoutScan(
                                    level,
                                    pokemon
                                )

                                scoutHoverPos.remove(
                                    pokemonId
                                )

                                scoutState[pokemonId] =
                                    "return_owner"

                            } else {

                                scoutScanTimer[pokemonId] =
                                    timer - 1

                                level.sendParticles(
                                    ParticleTypes.CLOUD,
                                    pokemon.x,
                                    pokemon.y,
                                    pokemon.z,
                                    1,
                                    0.3,
                                    0.1,
                                    0.3,
                                    0.0
                                )
                            }
                        }

                        "return_owner" -> {

                            if (
                                handleScoutReturn(
                                    pokemon,
                                    owner
                                )
                            ) {

                                val structure =
                                    scoutFoundStructure.remove(
                                        pokemonId
                                    )

                                println("RETURN STRUCTURE: $structure")

                                if (structure != null) {

                                    val name =
                                        structure.first

                                    val pos =
                                        structure.second

                                    sendMessage(
                                        owner,
                                        "${pokemon.displayName?.string} spotted a $name at X:${pos.x} Y:${pos.y} Z:${pos.z}",
                                        ChatFormatting.AQUA
                                    )

                                } else {

                                    sendMessage(
                                        owner,
                                        "${pokemon.displayName?.string} found no notable structures.",
                                        ChatFormatting.GRAY
                                    )
                                }

                                sendMessage(
                                    owner,
                                    "${pokemon.displayName?.string} completed its reconnaissance.",
                                    ChatFormatting.AQUA
                                )

                                scoutState.remove(pokemonId)
                                scoutTargetPos.remove(pokemonId)
                                scoutScanTimer.remove(pokemonId)

                                CommandState.activeCommands[pokemonId] =
                                    "idle"
                                announcedStates[pokemonId] = "idle"
                            }
                        }
                    }
                }

                "teleport" -> {

                    val ping =
                        PingManager.getPing(
                            owner.uuid
                        ) ?: run {

                            CommandState.activeCommands[
                                pokemonId
                            ] = "idle"

                            return@forEach
                        }

                    val targetPos =
                        ping.pos

                    val now = System.currentTimeMillis()
                    val lastTeleportEnd = CobblebrainWorldSave.getPlayerCooldown(owner.uuid.toString(), "TeleportCD")
                    val cdSeconds = config.actionSettings.teleport.cooldownSeconds
                    val teleportDuration = cdSeconds * 1000L

                    if (now < lastTeleportEnd) {
                        val remainingSec = kotlin.math.ceil((lastTeleportEnd - now) / 1000.0).toInt().coerceAtLeast(1)
                        if (announcedStates[pokemonId] == "teleport") {
                            sendMessage(
                                owner,
                                "${pokemon.displayName?.string} is recharging TELEPORT... (${remainingSec}s)",
                                ChatFormatting.LIGHT_PURPLE
                            )
                        }
                        CommandState.activeCommands[pokemonId] = "idle"
                        return@forEach
                    }

                    val teleportPos =
                        when (ping.direction) {

                            Direction.UP ->
                                ping.pos.above()

                            Direction.DOWN ->
                                ping.pos.above()

                            Direction.NORTH ->
                                ping.pos.north()

                            Direction.SOUTH ->
                                ping.pos.south()

                            Direction.EAST ->
                                ping.pos.east()

                            Direction.WEST ->
                                ping.pos.west()
                        }

                    val feetFree =
                        level.getBlockState(teleportPos)
                            .getCollisionShape(
                                level,
                                teleportPos
                            )
                            .isEmpty

                    val headFree =
                        level.getBlockState(
                            teleportPos.above()
                        )
                            .getCollisionShape(
                                level,
                                teleportPos.above()
                            )
                            .isEmpty

                    if (
                        !feetFree ||
                        !headFree
                    ) {

                        sendMessage(
                            owner,
                            "Teleport destination is blocked.",
                            ChatFormatting.RED
                        )

                        CommandState.activeCommands[
                            pokemonId
                        ] = "idle"

                        return@forEach
                    }

                    repeat(50) {

                        level.sendParticles(
                            ParticleTypes.PORTAL,
                            owner.x,
                            owner.y + 1.0,
                            owner.z,
                            1,
                            0.5,
                            1.0,
                            0.5,
                            0.0
                        )
                    }

                    level.playSound(
                        null,
                        owner.blockPosition(),
                        SoundEvents.ENDERMAN_TELEPORT,
                        SoundSource.PLAYERS,
                        1.0f,
                        0.8f
                    )

                    owner.teleportTo(
                        level,
                        teleportPos.x + 0.5,
                        teleportPos.y.toDouble(),
                        teleportPos.z + 0.5,
                        owner.yRot,
                        owner.xRot
                    )

                    repeat(50) {

                        level.sendParticles(
                            ParticleTypes.PORTAL,
                            targetPos.x + 0.5,
                            targetPos.y + 1.0,
                            targetPos.z + 0.5,
                            1,
                            0.5,
                            1.0,
                            0.5,
                            0.0
                        )
                    }

                    level.playSound(
                        null,
                        targetPos,
                        SoundEvents.ENDERMAN_TELEPORT,
                        SoundSource.PLAYERS,
                        1.0f,
                        0.8f
                    )

                    if (teleportDuration > 0) {
                        CobblebrainWorldSave.setPlayerCooldown(owner.uuid.toString(), "TeleportCD", now + teleportDuration)
                        PokemonCommands.syncCooldowns(owner)
                    }

                    teleportTargetPos.remove(
                        pokemonId
                    )

                    CommandState.activeCommands[
                        pokemonId
                    ] = "idle"

                    sendMessage(
                        owner,
                        "${pokemon.displayName?.string} teleported you.",
                        ChatFormatting.LIGHT_PURPLE
                    )
                }


                // APRIL FOOLS ACTIONS

                "nuke" -> {
                    if (!config.outputApril1) return@forEach
                    val pokemonId = pokemon.uuid

                    if (nukeActive.getOrDefault(pokemonId, false)) return@forEach

                    nukeActive[pokemonId] = true
                    nukeTimer[pokemonId] = 372 // 38.6 seconds
                }

                "psychic stand" -> {
                    if (!config.outputApril1) return@forEach
                    val id = pokemon.uuid

                    if (psychicStandActive.getOrDefault(id, false)) return@forEach

                    psychicStandActive[id] = true
                    psychicStandTimer[id] = 300 // 30s
                }

                "imaginary technique" -> {
                    if (!config.outputApril1) return@forEach
                    val pokemonId = pokemon.uuid

                    // Prevent repeating every tick
                    if (announcedStates[pokemonId] != "imaginary technique") {
                        sendMessage(
                            owner,
                            "Gomen... Amanai...",
                            ChatFormatting.LIGHT_PURPLE
                        )

                        announcedStates[pokemonId] = "imaginary technique"
                    }

                    // If already active, don't restart
                    if (imaginaryActive.getOrDefault(pokemonId, false)) return@forEach

                    imaginaryActive[pokemonId] = true
                    imaginaryTimer[pokemonId] = 120
                }

                "final judgment" -> {
                    if (!config.outputApril1) return@forEach
                    val pokemonId = pokemon.uuid

                    if (announcedStates[pokemonId] != "final judgment") {
                        sendMessage(owner, "With the power of Rayquaza, I summon: FINAL JUDGMENT", ChatFormatting.YELLOW)
                        announcedStates[pokemonId] = "final judgment"
                    }

                    if (finalJudgmentActive.getOrDefault(pokemonId, false)) return@forEach

                    finalJudgmentActive[pokemonId] = true
                    finalJudgmentTimer[pokemonId] = 120 // 6 seconds total
                }

                "ssstyle" -> {
                    if (!config.outputApril1) return@forEach
                    val id = owner.uuid

                    if (ssStyleActive.getOrDefault(id, false)) return@forEach

                    sendMessage(owner, "Machine… I will cut you down.", ChatFormatting.RED)

                    ssStyleActive[id] = true
                    ssStyleTimer[id] = 4600
                    ssStyleKills[id] = 0
                }

                "fireball machine" -> {
                    if (!config.outputApril1) return@forEach
                    val primaryType = cobblemonPokemon.types.firstOrNull()?.name ?: return@forEach
                    if (primaryType.lowercase() != "fire") return@forEach

                    val pokemonId = pokemon.uuid

                    val cooldown = fireballCooldown.getOrDefault(pokemonId, 0)
                    if (cooldown > 0) {
                        fireballCooldown[pokemonId] = cooldown - 1
                        return@forEach
                    }

                    val state = fireballState.getOrDefault(pokemonId, "hostile")

                    val toRemove = mutableListOf<UUID>()

                    activeFireballs.forEach { id ->
                        val entity = level.getEntity(id)

                        if (entity !is SmallFireball || !entity.isAlive) {
                            toRemove.add(id)
                            return@forEach
                        }

                        // Collided or nearly stopped
                        if (entity.horizontalCollision || entity.verticalCollision) {

                            level.explode(
                                null,
                                entity.x,
                                entity.y,
                                entity.z,
                                1.5f, // explosion strength
                                Level.ExplosionInteraction.TNT // breaks blocks
                            )

                            entity.discard()
                            toRemove.add(id)
                        }
                    }

                    toRemove.forEach { activeFireballs.remove(it) }

                    when (state) {

                        // PHASE 1 — HOSTILE
                        "hostile" -> {
                            val target = findClosestMonsterToPokemon(level, pokemon)

                            if (target != null && pokemon.distanceTo(target) <= 150) {
                                val dx = target.x - pokemon.x
                                val dy = (target.y + target.eyeHeight - pokemon.y) * 0.45
                                val dz = target.z - pokemon.z

                                shootFireball(level, pokemon, dx, dy, dz)
                                fireballCooldown[pokemonId] = 1
                            } else {
                                fireballState[pokemonId] = "waiting"
                                fireballWait[pokemonId] = 100

                                sendMessage(
                                    owner,
                                    "${pokemon.displayName?.string} can't find enemies...",
                                    ChatFormatting.RED
                                )
                            }
                        }

                        // PHASE 2 — WAITING
                        "waiting" -> {
                            val wait = fireballWait.getOrDefault(pokemonId, 0)

                            if (wait > 0) {
                                fireballWait[pokemonId] = wait - 1
                            } else {
                                fireballState[pokemonId] = "passive"
                            }
                        }

                        // PHASE 3 — PASSIVE
                        "passive" -> {
                            val range = 150.0
                            val box = pokemon.boundingBox.inflate(range)

                            val target = level.getEntitiesOfClass(LivingEntity::class.java, box)
                                .filter { it.isAlive && it !is Monster && it != pokemon }
                                .minByOrNull { it.distanceTo(pokemon) }

                            if (target != null) {
                                val dx = target.x - pokemon.x
                                val dy = (target.y + target.eyeHeight - pokemon.y) * 0.45
                                val dz = target.z - pokemon.z

                                shootFireball(level, pokemon, dx, dy, dz)
                                fireballCooldown[pokemonId] = 1
                            } else {
                                fireballState[pokemonId] = "random"
                            }
                        }

                        // PHASE 4 — RANDOM
                        "random" -> {
                            val dx = (level.random.nextDouble() - 0.5) * 2
                            val dy = (level.random.nextDouble() - 0.2) * 0.45
                            val dz = (level.random.nextDouble() - 0.5) * 2

                            shootFireball(level, pokemon, dx, dy, dz)
                            fireballCooldown[pokemonId] = 1
                        }
                    }
                }
            }
        }
    }
}

fun sendMessage(player: ServerPlayer?, text: String, color: ChatFormatting) {
    player?.sendSystemMessage(Component.literal(text).withStyle(color))
}

private fun findClosestNonPlayerLiving(level: ServerLevel, source: LivingEntity): LivingEntity? {
    val range = 16.0
    val box = AABB(
        source.x - range, source.y - range, source.z - range,
        source.x + range, source.y + range, source.z + range
    )

    val list = level.getEntitiesOfClass(LivingEntity::class.java, box) { e ->
        isEnemy(source, e)
    }

    return list.minByOrNull { it.distanceTo(source) }
}


private fun findClosestMonster(level: ServerLevel, player: ServerPlayer): LivingEntity? {
    val range = 16.0
    val box = player.boundingBox.inflate(range)

    return level.getEntitiesOfClass(Mob::class.java, box) { mob ->
        mob.isAlive &&
                mob.type.category == MobCategory.MONSTER &&
                mob !is PokemonEntity &&
                isEnemy(player, mob) // ensure allies are not targeted
    }.minByOrNull { it.distanceTo(player) }
}

private fun findClosestMonsterToPokemon(level: ServerLevel, pokemon: LivingEntity): LivingEntity? {
    val range = 150.0
    val box = pokemon.boundingBox.inflate(range)

    return level.getEntitiesOfClass(Mob::class.java, box) { mob ->
        mob.isAlive &&
                mob.type.category == MobCategory.MONSTER &&
                mob !is PokemonEntity &&
                isEnemy(pokemon, mob) // use pokemon as source
    }.minByOrNull { it.distanceTo(pokemon) }
}


private fun isEnemy(source: LivingEntity, target: LivingEntity): Boolean {
    if (target == source) return false

    // Never attack owner
    if (source is PokemonEntity && target is ServerPlayer) {
        if (source.ownerUUID == target.uuid) {
            return false
        }
        // Attack other players only if PvP is enabled
        return config.allowPokemonPVP
    }

    // Pokémon
    if (target is PokemonEntity) {
        val sourceOwner = (source as? PokemonEntity)?.ownerUUID
        val targetOwner = target.ownerUUID
        return config.allowPokemonPVP && sourceOwner != targetOwner
    }

    // Tamable mobs (wolves, cats, horses etc.)
    if (target is TamableAnimal && target.isTame) {
        return false
    }


    // Non-aggressive mobs with custom tag -> never enemies
    if (target.hasCustomName() && target is Mob && target.type.category != MobCategory.MONSTER) {
        return false
    }

    // Any other mob is only an enemy if PvE is enabled
    return config.allowPokemonPVE
}

fun determineFoodTier(item: Item): FoodTier {
    return when (
        // RARE – gold / enchanted
        item) {
        Items.GOLDEN_APPLE, Items.ENCHANTED_GOLDEN_APPLE -> FoodTier.RARE

        // UNCOMMON – cooked / medium craft
        Items.COOKED_BEEF, Items.COOKED_CHICKEN, Items.COOKED_PORKCHOP, Items.COOKED_MUTTON,
        Items.COOKED_RABBIT, Items.COOKED_COD, Items.COOKED_SALMON, Items.BAKED_POTATO,
        Items.BREAD, Items.PUMPKIN_PIE, Items.RABBIT_STEW, Items.MUSHROOM_STEW, Items.GOLDEN_CARROT -> FoodTier.UNCOMMON

        else -> FoodTier.COMMON
    }
}

fun hasTypeBonus(pokemon: PokemonEntity, item: Item): Boolean {
    val types = pokemon.pokemon.types.map { it.name.lowercase() }
    return when {
        "grass" in types && (
                item == Items.WHEAT ||
                        item == Items.CARROT ||
                        item == Items.POTATO ||
                        item == Items.BEETROOT ||
                        item == Items.SWEET_BERRIES
                ) -> true

        "fire" in types && (
                item == Items.COOKED_BEEF ||
                        item == Items.COOKED_CHICKEN ||
                        item == Items.COOKED_PORKCHOP ||
                        item == Items.COOKED_MUTTON
                ) -> true

        "water" in types && (
                item == Items.COD ||
                        item == Items.SALMON ||
                        item == Items.COOKED_COD ||
                        item == Items.COOKED_SALMON
                ) -> true

        "poison" in types && item == Items.ROTTEN_FLESH -> true
        "fairy" in types && (
                item == Items.CAKE ||
                        item == Items.PUMPKIN_PIE
                ) -> true

        "steel" in types && (
                item == Items.GOLDEN_APPLE ||
                        item == Items.ENCHANTED_GOLDEN_APPLE ||
                        item == Items.GOLDEN_CARROT
                ) -> true

        else -> false
    }
}

fun increaseFriendship(pokemonEntity: PokemonEntity, amount: Int) {
    val pokemon = pokemonEntity.pokemon
    pokemon.incrementFriendship(amount)
}

fun givePokemonExp(pokemonEntity: PokemonEntity, amount: Int) {
    val pokemon = pokemonEntity.pokemon
    pokemon.addExperience(FoodExperienceSource, amount)
    pokemonEntity.level().broadcastEntityEvent(pokemonEntity, 7.toByte())
}

fun applyCobblemonBerryEffects(pokemon: PokemonEntity, stack: ItemStack) {
    val id = BuiltInRegistries.ITEM.getKey(stack.item)
    val path = id.path

    when {
        path.contains("oran") -> {
            pokemon.addEffect(
                MobEffectInstance(
                    MobEffects.REGENERATION,
                    120,
                    0
                )
            )
        }

        // Greater heal
        path.contains("sitrus") -> {
            pokemon.addEffect(
                MobEffectInstance(
                    MobEffects.REGENERATION,
                    200,
                    1
                )
            )
        }

        path.contains("chesto") -> {
            pokemon.removeEffect(MobEffects.MOVEMENT_SLOWDOWN)
            pokemon.addEffect(
                MobEffectInstance(
                    MobEffects.MOVEMENT_SPEED,
                    200,
                    0
                )
            )
        }

        // Cure poison
        path.contains("pecha") -> {
            pokemon.removeEffect(MobEffects.POISON)
        }

        // Cure burn
        path.contains("rawst") -> {
            pokemon.clearFire()
            pokemon.removeEffect(MobEffects.WEAKNESS)
            pokemon.addEffect(
                MobEffectInstance(
                    MobEffects.FIRE_RESISTANCE,
                    200,
                    0
                )
            )
        }

        // Cure freeze
        path.contains("aspear") -> {
            pokemon.addEffect(
                MobEffectInstance(
                    MobEffects.DAMAGE_RESISTANCE,
                    200,
                    0
                )
            )
        }

        // Recover PP
        path.contains("leppa") -> {
            givePokemonExp(pokemon, 10)
        }

        // Cure all status conditions
        path.contains("lum") -> {

            val negative = listOf(
                MobEffects.POISON,
                MobEffects.WITHER,
                MobEffects.WEAKNESS,
                MobEffects.MOVEMENT_SLOWDOWN,
                MobEffects.BLINDNESS,
                MobEffects.HUNGER
            )

            negative.forEach { pokemon.removeEffect(it) }
            pokemon.clearFire()
        }

        path.contains("chople") -> {
            pokemon.addEffect(
                MobEffectInstance(
                    MobEffects.DAMAGE_RESISTANCE,
                    200,
                    0
                )
            )
        }

        path.contains("liechi") -> {
            pokemon.addEffect(
                MobEffectInstance(
                    MobEffects.DAMAGE_BOOST,
                    200,
                    0
                )
            )
        }


    }

    // Cobblemon berries and foods restore fullness
    val p = pokemon.pokemon
    p.currentFullness = (p.currentFullness + 1).coerceAtMost(p.getMaxFullness())
}

fun applyFoodEffects(
    pokemon: PokemonEntity,
    foodComponent: FoodProperties,
    tier: FoodTier,
    item: Item
): Boolean {

    // Failsafe: ensure minimum base value of 0.5 if food lacks nutrition/saturation
    val rawValue = foodComponent.nutrition().toFloat() + foodComponent.saturation()
    val baseValue = rawValue.coerceAtLeast(0.5f)

    val bonus = hasTypeBonus(pokemon, item)

    // Vanilla foods
    when (tier) {

        FoodTier.COMMON -> {
            var healAmount = baseValue * 0.8f
            if (bonus) healAmount *= 1.2f
            pokemon.heal(healAmount)

            // Grant proportional fullness
            val p = pokemon.pokemon
            val gain = (baseValue).toInt()
            p.currentFullness = (p.currentFullness + gain).coerceAtMost(p.getMaxFullness())
        }

        FoodTier.UNCOMMON -> {
            var healAmount = baseValue * 0.8f
            if (bonus) healAmount *= 1.2f
            pokemon.heal(healAmount)

            increaseFriendship(pokemon, if (bonus) 4 else 2)
            givePokemonExp(pokemon, (baseValue * 0.7).toInt())

            // Grant proportional fullness (greater)
            val p = pokemon.pokemon
            val gain = (baseValue * 2).toInt()
            p.currentFullness = (p.currentFullness + gain).coerceAtMost(p.getMaxFullness())
        }

        FoodTier.RARE -> {
            pokemon.heal(pokemon.maxHealth)

            increaseFriendship(pokemon, if (bonus) 10 else 7)
            givePokemonExp(pokemon, (baseValue).toInt())

            pokemon.addEffect(
                MobEffectInstance(
                    MobEffects.REGENERATION,
                    if (bonus) 400 else 200,
                    1
                )
            )

            // Fill fullness completely
            pokemon.pokemon.currentFullness = pokemon.pokemon.getMaxFullness()
        }
    }

    val level = pokemon.level()

    if (bonus && level is ServerLevel) {
        level.sendParticles(
            ParticleTypes.HEART,
            pokemon.x,
            pokemon.y + 1.0,
            pokemon.z,
            5,
            0.3, 0.3, 0.3,
            0.0
        )
    }

    return bonus
}

fun findFishingSpot(
    level: ServerLevel,
    center: BlockPos,
    range: Int
): FishingSpot? {

    return BlockPos.betweenClosed(
        center.offset(-range, -3, -range),
        center.offset(range, 3, range)
    )
        .map { it.immutable() }
        .mapNotNull { pos ->

            if (
                !level.getBlockState(pos)
                    .fluidState
                    .isSource
            ) {
                return@mapNotNull null
            }

            // Depth check
            var depth = 0

            for (i in 0..20) {

                val check = pos.below(i)

                if (
                    !level.getBlockState(check)
                        .fluidState
                        .isSource
                ) {
                    break
                }

                depth++
            }

            // Tier 1 requires minimum depth
            if (depth < 3)
                return@mapNotNull null

            // Connected water check
            val visited = mutableSetOf<BlockPos>()
            val queue = ArrayDeque<BlockPos>()

            queue.add(pos)
            visited.add(pos)

            while (
                queue.isNotEmpty() &&
                visited.size < 20
            ) {

                val current =
                    queue.removeFirst()

                listOf(
                    current.north(),
                    current.south(),
                    current.east(),
                    current.west()
                ).forEach { next ->

                    if (
                        next !in visited &&
                        level.getBlockState(next)
                            .fluidState
                            .isSource
                    ) {

                        visited.add(next)
                        queue.add(next)
                    }
                }
            }

            val connected = visited.size

            // Tier 1 requires at least 9 connected blocks
            if (connected < 9)
                return@mapNotNull null

            val deepSpot =
                depth >= 5 &&
                        connected >= 20

            FishingSpot(
                pos,
                deepSpot
            )
        }
        .minByOrNull {
            it.pos.distManhattan(center)
        }
}

private val fishLootTable = listOf(
    Items.COD,
    Items.SALMON,
    Items.TROPICAL_FISH,
    Items.PUFFERFISH
)

private val junkLootTable = listOf(
    Items.STRING,
    Items.BONE,
    Items.STICK,
    Items.LEATHER,
    Items.LILY_PAD
)

private val treasureLootTable = listOf(
    Items.NAME_TAG,
    Items.SADDLE,
    Items.NAUTILUS_SHELL
)

fun generateFishingLoot(
    level: ServerLevel,
    pokemon: PokemonEntity,
    deepSpot: Boolean
): ItemStack {

    var rolls = 1 + config.actionSettings.fish.luckBonus.coerceAtLeast(0)

    if (pokemon.pokemon.friendship >= 180)
        rolls++

    if (
        pokemon.pokemon.currentFullness >=
        pokemon.pokemon.getMaxFullness() * 0.8
    )
        rolls++

    var bestItem = ItemStack(Items.COD)
    var bestTier = 0

    repeat(rolls) {

        val roll = level.random.nextDouble()

        val allowTreasure = config.actionSettings.fish.allowTreasureLoot
        val treasureChance =
            if (!allowTreasure) 0.0
            else if (deepSpot) 0.15
            else 0.05

        val junkChance = 0.10
        val fishChance =
            1.0 - treasureChance - junkChance

        val tier: Int
        val item: Item

        when {

            roll < fishChance -> {

                tier = 1
                item = fishLootTable.random()
            }

            roll < fishChance + junkChance -> {

                tier = 2
                item = junkLootTable.random()
            }

            else -> {

                tier = 3

                if (
                    deepSpot &&
                    level.random.nextFloat() < 0.35f
                ) {

                    if (tier > bestTier) {

                        bestTier = tier
                        bestItem =
                            createEnchantedFishingBook(level)
                    }

                    return@repeat
                }

                item =
                    treasureLootTable.random()
            }
        }

        if (tier > bestTier) {

            bestTier = tier
            bestItem = ItemStack(item)
        }
    }

    val maxRewards = config.actionSettings.fish.maxFishRewardCount.coerceAtLeast(1)
    bestItem.count = if (maxRewards > 1) (1..maxRewards).random() else 1
    return bestItem
}

fun createEnchantedFishingBook(
    level: ServerLevel
): ItemStack {

    val enchantRegistry =
        level.registryAccess()
            .registryOrThrow(
                Registries.ENCHANTMENT
            )

    val book =
        ItemStack(Items.ENCHANTED_BOOK)

    val enchantments = listOf(
        Enchantments.MENDING,
        Enchantments.UNBREAKING,
        Enchantments.FORTUNE,
        Enchantments.LOOTING,
        Enchantments.EFFICIENCY,
        Enchantments.SHARPNESS,
        Enchantments.PROTECTION,
        Enchantments.FEATHER_FALLING,
        Enchantments.POWER,
        Enchantments.LUCK_OF_THE_SEA
    )

    val enchantment =
        enchantments.random()

    val levelRoll =
        1 + level.random.nextInt(4)

    book.enchant(
        enchantRegistry.getHolderOrThrow(
            enchantment
        ),
        levelRoll
    )

    return book
}

fun playFishingLootSound(
    level: ServerLevel,
    pokemon: Mob,
    loot: ItemStack?
) {

    when (loot?.item) {
        Items.NAME_TAG, Items.SADDLE, Items.NAUTILUS_SHELL, Items.ENCHANTED_BOOK -> {

            level.playSound(
                null,
                pokemon.blockPosition(),
                SoundEvents.PLAYER_LEVELUP,
                SoundSource.NEUTRAL,
                0.8f,
                1.2f
            )
        }
        else -> {

            level.playSound(
                null,
                pokemon.blockPosition(),
                SoundEvents.ITEM_FRAME_REMOVE_ITEM,
                SoundSource.NEUTRAL,
                1.0f,
                0.8f
            )
        }
    }
}

fun suspendFollowGoal(pokemon: Mob) {
    if (disabledGoals.containsKey(pokemon.uuid)) return
    val getGoals = MobBridge.getGoals ?: return
    val toDisable = getGoals(pokemon)
        .filter {
            it is FollowOwnerGoal || it is LookAtPlayerGoal || it is RandomLookAroundGoal ||
            it.javaClass.simpleName.contains("Follow", ignoreCase = true)
        }

    if (toDisable.isNotEmpty()) {
        disabledGoals[pokemon.uuid] = toDisable

        toDisable.forEach {
            MobBridge.removeGoal?.invoke(
                pokemon,
                it
            )
        }
    }
}

fun disableFollowGoal(pokemon: Mob) = suspendFollowGoal(pokemon)

fun restoreFollowGoal(
    pokemon: Mob
) {
    disabledGoals.remove(
        pokemon.uuid
    )?.forEach { goal ->

        MobBridge.addGoal?.invoke(
            pokemon,
            2,
            goal
        )
    }
}

fun isCobblemonPokemonResting(cobblemonPokemon: com.cobblemon.mod.common.pokemon.Pokemon): Boolean {
    val entity = cobblemonPokemon.entity ?: return false
    if (entity.isRemoved || !entity.isAlive) return false
    val cmd = CommandState.activeCommands[entity.uuid]
    return cmd == "rest" || cmd == "sit"
}

fun spawnNightmareParticles(
    level: ServerLevel,
    pokemon: PokemonEntity
) {

    val radius = 5.0

    for (i in 0 until 20) {

        val angle =
            (Math.PI * 2.0 / 20.0) * i

        val x =
            pokemon.x +
                    cos(angle) * radius

        val z =
            pokemon.z +
                    sin(angle) * radius

        level.sendParticles(
            ParticleTypes.SOUL_FIRE_FLAME,
            x,
            pokemon.y + 0.2,
            z,
            1,
            0.0,
            0.0,
            0.0,
            0.0
        )
    }

    repeat(4) {

        level.sendParticles(
            ParticleTypes.LARGE_SMOKE,
            pokemon.x,
            pokemon.y + 0.2,
            pokemon.z,
            1,
            1.5,
            0.3,
            1.5,
            0.0
        )
    }
}

fun applyNightmareAura(
    level: ServerLevel,
    pokemon: PokemonEntity,
) {

    val radius = config.actionSettings.nightmare.nightmareRadius.coerceAtLeast(1).toDouble()

    val entities =
        level.getEntitiesOfClass(
            LivingEntity::class.java,
            pokemon.boundingBox.inflate(radius)
        ) {
            it != pokemon &&
                    isEnemy(pokemon, it)
        }

    val nightmareAmp = (config.actionSettings.nightmare.effectLevel - 1).coerceAtLeast(0)

    entities.forEach { target ->

        target.addEffect(
            MobEffectInstance(
                MobEffects.WEAKNESS,
                60,
                nightmareAmp
            )
        )

        target.addEffect(
            MobEffectInstance(
                MobEffects.MOVEMENT_SLOWDOWN,
                60,
                0
            )
        )

        target.addEffect(
            MobEffectInstance(
                MobEffects.CONFUSION,
                60,
                0
            )
        )

        if (target is ServerPlayer) {

            target.addEffect(
                MobEffectInstance(
                    MobEffects.DARKNESS,
                    60,
                    0
                )
            )
        }

        if (
            target is Mob &&
            nightmareFearTimer[target.uuid] == null &&
            level.random.nextFloat() < 0.30f
        ) {

            nightmareFearTimer[target.uuid] = 100
        }
    }
}

fun handleScoutTakeoff(
    pokemon: PokemonEntity,
    owner: ServerPlayer
): Boolean {

    suspendFollowGoal(pokemon)

    val pokemonId = pokemon.uuid

    if (
        !pokemon.level()
            .canSeeSky(
                owner.blockPosition()
            )
    ) {
        return false
    }

    val target =
        scoutTargetPos[pokemonId]
            ?: owner.blockPosition().above(15).also {
                scoutTargetPos[pokemonId] = it
            }

    pokemon.navigation.moveTo(
        target.x + 0.5,
        target.y.toDouble(),
        target.z + 0.5,
        1.3
    )

    val timer =
        scoutScanTimer.getOrDefault(
            pokemonId,
            200
        )

    scoutScanTimer[pokemonId] =
        timer - 1

    if (timer <= 0) {
        return false
    }

    return pokemon.distanceToSqr(
        target.x + 0.5,
        target.y + 0.5,
        target.z + 0.5
    ) < 9.0
}

fun handleScoutScan(
    level: ServerLevel,
    pokemon: PokemonEntity
) {
    println("SCAN EXECUTED")
    val radius =
        maxOf(
            64.0,
            pokemon.blockY * 2.0
        )

    level.getEntitiesOfClass(
        LivingEntity::class.java,
        pokemon.boundingBox.inflate(radius)
    ) { entity ->

        entity != pokemon &&
                entity.uuid != pokemon.ownerUUID &&
                (
                        entity is PokemonEntity ||
                                isEnemy(
                                    pokemon,
                                    entity
                                )
                        ) &&
                pokemon.hasLineOfSight(entity)
    }.forEach {

        println("FOUND: $it")
        it.addEffect(
            MobEffectInstance(
                MobEffects.GLOWING,
                400,
                0
            )
        )
    }

    level.getEntitiesOfClass(
        ItemEntity::class.java,
        pokemon.boundingBox.inflate(radius)
    ) { item ->

        pokemon.hasLineOfSight(item)
    }.forEach {

        it.setGlowingTag(true)
        scoutGlowItems[it.uuid] = 400
    }

    var nearestName: String? = null
    var nearestPos: BlockPos? = null
    var nearestDistance = Double.MAX_VALUE

    scoutStructures.forEach { (name, tag) ->

        val pos =
            level.findNearestMapStructure(
                tag,
                pokemon.blockPosition(),
                (radius * 5).toInt(),
                false
            )

        if (pos == null)
            return@forEach

        if (
            !canScoutDetectStructure(
                level,
                tag,
                pos
            )
        ) {
            return@forEach
        }

        val distanceSq = pos.distSqr(pokemon.blockPosition())
        val distance = sqrt(distanceSq)

        println(
            "Scout found $name at ${distance.toInt()} blocks (search radius = ${(radius * 5).toInt()})"
        )

        if (distance < nearestDistance) {

            nearestDistance =
                distance

            nearestName =
                name

            nearestPos =
                pos
        }
    }

    if (
        nearestName != null &&
        nearestPos != null
    ) {

        val realY =
            level.getHeight(
                Heightmap.Types.WORLD_SURFACE,
                nearestPos.x,
                nearestPos.z
            )

        scoutFoundStructure[pokemon.uuid] =
            nearestName to BlockPos(
                nearestPos.x,
                realY,
                nearestPos.z
            )
    }

    repeat(25) {

        level.sendParticles(
            ParticleTypes.CLOUD,
            pokemon.x,
            pokemon.y,
            pokemon.z,
            1,
            2.0,
            1.0,
            2.0,
            0.0
        )
    }
}

fun handleScoutReturn(
    pokemon: PokemonEntity,
    owner: ServerPlayer
): Boolean {

    pokemon.navigation.moveTo(
        owner,
        1.2
    )

    return pokemon.distanceTo(owner) < 3.0
}

// 1 APRIL
fun shootFireball(level: ServerLevel, pokemon: Mob, dx: Double, dy: Double, dz: Double) {
    val norm = sqrt(dx * dx + dy * dy + dz * dz)
    if (norm == 0.0) return

    val direction = Vec3(dx / norm, dy / norm, dz / norm)

    val fireball = SmallFireball(
        level,
        pokemon,
        direction
    )

    activeFireballs.add(fireball.uuid)

    val offset = 1.2 // forward distance

    fireball.setPos(
        pokemon.x + direction.x * offset,
        pokemon.y + pokemon.eyeHeight * 0.8,
        pokemon.z + direction.z * offset
    )

    level.addFreshEntity(fireball)

    level.playSound(
        null,
        pokemon.blockPosition(),
        SoundEvents.BLAZE_SHOOT,
        SoundSource.HOSTILE,
        0.6f,
        (0.8f + level.random.nextFloat() * 0.4f)
    )
}

fun applyNukeKnockback(level: ServerLevel, x: Double, y: Double, z: Double) {
    val radius = 30.0

    val entities = level.getEntitiesOfClass(
        LivingEntity::class.java,
        AABB(
            x - radius, y - radius, z - radius,
            x + radius, y + radius, z + radius
        )
    )

    entities.forEach { entity ->
        val dx = entity.x - x
        val dy = entity.y - y
        val dz = entity.z - z

        val distance = sqrt(dx * dx + dy * dy + dz * dz)
        if (distance == 0.0) return@forEach

        val strength = (1.5 - (distance / radius)).coerceAtLeast(0.1)

        entity.push(
            dx / distance * strength * 3.5, // horizontal
            0.8 * strength,                 // vertical
            dz / distance * strength * 3.5
        )
    }
}

fun createNuke(level: ServerLevel, x: Double, y: Double, z: Double) {
    val radius = 112 // ~7 chunks
    val step = 8

    for (dx in -radius..radius step step) {
        for (dz in -radius..radius step step) {

            val distance = sqrt((dx * dx + dz * dz).toDouble())
            if (distance > radius) continue

            val px = x + dx
            val pz = z + dz

            level.explode(
                null,
                px,
                y,
                pz,
                4.0f,
                Level.ExplosionInteraction.BLOCK // destroys blocks
            )
        }
    }
}

fun canScoutDetectStructure(
    level: ServerLevel,
    tag: TagKey<Structure>,
    pos: BlockPos
): Boolean {

    if (tag in scoutSurfaceStructures)
        return true

    val surfaceY =
        level.getHeight(
            Heightmap.Types.WORLD_SURFACE,
            pos.x,
            pos.z
        )

    println("TAG: $tag")
    println("SURFACE STRUCTURE: ${tag in scoutSurfaceStructures}")
    println("POS: $pos")

    return pos.y >= surfaceY - 20
}

fun handleNukeSystem(level: ServerLevel) {
    val toRemove = mutableListOf<UUID>()

    nukeActive.forEach { (pokemonId, active) ->
        if (!active) return@forEach

        val pokemon = level.getEntity(pokemonId) as? Mob ?: return@forEach
        val ownerUUID = (pokemon as? PokemonEntity)?.ownerUUID
        val owner = ownerUUID?.let { level.server.playerList.getPlayer(it) }

        val time = nukeTimer.getOrDefault(pokemonId, 0)

        if (time <= 0) {
            val target = findClosestMonsterToPokemon(level, pokemon)

            val x = target?.x ?: pokemon.x
            val y = target?.y ?: pokemon.y
            val z = target?.z ?: pokemon.z

            if (time % 3 == 0) {
                repeat(3) {
                    val offsetX = (level.random.nextDouble() - 0.5) * 6
                    val offsetZ = (level.random.nextDouble() - 0.5) * 6

                    createNuke(level, x + offsetX, y, z + offsetZ)
                }

                applyNukeKnockback(level, x, y, z)

                level.playSound(
                    null,
                    BlockPos.containing(x, y, z),
                    SoundEvents.GENERIC_EXPLODE.value(),
                    SoundSource.HOSTILE,
                    5.0f,
                    0.6f
                )
            }

            if (time <= -100) {
                toRemove.add(pokemonId)
            }

            nukeTimer[pokemonId] = time - 1
            return@forEach
        }

        // countdown
        val elapsed = 372 - time

        // 0.0s — WARNING + MUSIC
        if (elapsed == 0) {
            sendMessage(
                owner,
                "INCOMING NUKE...",
                ChatFormatting.DARK_RED
            )

            //val sound = SoundEvent.createVariableRangeEvent(
                //ResourceLocation("cobblebrain", "nuke_music")
            //)

            //level.playSeededSound(
                //null,
                //pokemon.x,
                //pokemon.y,
                //pokemon.z,
                //sound,
                //SoundSource.RECORDS,
                //3.0f,
                //1.0f,
                //level.random.nextLong()
            //)
        }

        // 3.3s — LEVITATE + PARTICLES
        if (elapsed >= 66) {
            pokemon.addEffect(
                MobEffectInstance(
                    MobEffects.LEVITATION,
                    10,
                    1
                )
            )

            repeat(5) {
                level.sendParticles(
                    ParticleTypes.FLAME,
                    pokemon.x,
                    pokemon.y + 1.0,
                    pokemon.z,
                    1,
                    0.3, 0.5, 0.3,
                    0.0
                )
            }
        }

        // 6.4s — TELA PISCANDO
        if (elapsed >= 128 && elapsed % 20 == 0) {
            println("piscar")
            // triggerRedFlash(owner)
        }

        // ↓ decrementa no final
        nukeTimer[pokemonId] = time - 1
    }

    // cleanup seguro
    toRemove.forEach {
        nukeActive.remove(it)
        nukeTimer.remove(it)
    }
}

fun handlePsychicStand(level: ServerLevel) {
    val toRemove = mutableListOf<UUID>()

    psychicStandActive.forEach { (pokemonId, active) ->
        if (!active) return@forEach

        val pokemon = level.getEntity(pokemonId) as? Mob ?: return@forEach
        val time = psychicStandTimer.getOrDefault(pokemonId, 0)
        val ownerUUID = (pokemon as? PokemonEntity)?.ownerUUID

        if (time <= 0) {
            val radius = 96.0

            val entities = level.getEntitiesOfClass(
                LivingEntity::class.java,
                pokemon.boundingBox.inflate(radius)
            )

            entities.forEach { entity ->
                entity.removeEffect(MobEffects.LEVITATION)
            }

            toRemove.add(pokemonId)
            return@forEach
        }

        //if (time == 300) {
            //val sound = SoundEvent.createVariableRangeEvent(
                //ResourceLocation("cobblebrain", "psychicstand_music")
            //)

            //level.playSeededSound(
                //null,
                //pokemon.x,
                //pokemon.y,
                //pokemon.z,
                //sound,
                //SoundSource.RECORDS,
                //3.0f,
                //1.0f,
                //level.random.nextLong()
            //)
        //}

        // dia/noite
        val interval = 6

        if (time % interval == 0) {
            val current = level.dayTime % 24000

            if (current < 12000) {
                level.dayTime = level.dayTime - current + 13000
            } else {
                level.dayTime = level.dayTime - current + 1000
            }
        }

        // levitacao
        val radius = 96.0

        val entities = level.getEntitiesOfClass(
            LivingEntity::class.java,
            pokemon.boundingBox.inflate(radius)
        )

        entities.forEach { entity ->
            if (entity != pokemon && entity.uuid != ownerUUID) {
                entity.addEffect(
                    MobEffectInstance(
                        MobEffects.LEVITATION,
                        10,
                        1
                    )
                )
            }
        }

        // particulas
        repeat(10) {
            level.sendParticles(
                ParticleTypes.PORTAL,
                pokemon.x,
                pokemon.y + 1.0,
                pokemon.z,
                1,
                1.0, 1.0, 1.0,
                0.0
            )
        }

        psychicStandTimer[pokemonId] = time - 1
    }

    toRemove.forEach {
        psychicStandActive.remove(it)
        psychicStandTimer.remove(it)
    }
}

fun handleImaginaryTechnique(level: ServerLevel) {
    val toRemove = mutableListOf<UUID>()

    imaginaryActive.forEach { (pokemonId, active) ->
        if (!active) return@forEach

        val pokemon = level.getEntity(pokemonId) as? Mob ?: return@forEach
        val time = imaginaryTimer.getOrDefault(pokemonId, 0)

        if (time <= 0) {
            toRemove.add(pokemonId)
            return@forEach
        }

        val elapsed = 120 - time

        // START + TARGET
        if (time == 120) {
            //val sound = SoundEvent.createVariableRangeEvent(
                //ResourceLocation("cobblebrain", "imaginarytechnique_music")
            //)

            //level.playSeededSound(
                //null,
                //pokemon.x,
                //pokemon.y,
                //pokemon.z,
                //sound,
                //SoundSource.RECORDS,
                //3.0f,
                //1.0f,
                //level.random.nextLong()
            //)

            val target = findTarget(level, pokemon)

            if (target != null) {
                imaginaryTarget[pokemonId] = target.uuid
                target.addEffect(MobEffectInstance(MobEffects.GLOWING, 500, 0))
            }
        }

        if (elapsed <= 105 || imaginaryRunning.contains(pokemonId)) {
            val targetY = pokemon.y + 0.05

            pokemon.setDeltaMovement(0.0, 0.0, 0.0)
            pokemon.setPos(pokemon.x, targetY, pokemon.z)
            pokemon.fallDistance = 0f

            pokemon.addEffect(
                MobEffectInstance(MobEffects.SLOW_FALLING, 10, 0, false, false)
            )
        }

        // red + blue be like:
        if (elapsed in 20..40) {
            spawnSphere(level, pokemon, ParticleTypes.SOUL_FIRE_FLAME, 2.0)
        }

        if (elapsed in 40..60) {
            spawnSphere(level, pokemon, ParticleTypes.FLAME, 2.0)
        }

        if (elapsed in 60..100) {
            spawnSphere(level, pokemon, ParticleTypes.PORTAL, 6.0)

            level.sendParticles(
                ParticleTypes.PORTAL,
                pokemon.x,
                pokemon.y + 1.5,
                pokemon.z,
                50,
                1.5, 1.5, 1.5,
                0.2
            )
        }

        if (elapsed == 100 && !imaginaryRunning.contains(pokemonId)) {
            imaginaryRunning.add(pokemonId)
        }

        if (imaginaryRunning.contains(pokemonId)) {

            val targetUUID = imaginaryTarget[pokemonId]
            val target = targetUUID?.let { level.getEntity(it) as? LivingEntity }

            val direction = if (target != null) {
                target.eyePosition.subtract(pokemon.eyePosition).normalize()
            } else {
                pokemon.lookAngle
            }

            val start = pokemon.eyePosition.add(direction.scale(2.5))

            val speed = 1.2 + (elapsed * 0.05)
            val distance = (elapsed - 100) * speed

            if (distance > 0) {

                val pos = start.add(direction.scale(distance))
                val radius = 2.5 + (elapsed - 100) * 0.15

                // esfera
                repeat(60) {
                    val theta = level.random.nextDouble() * Math.PI * 2
                    val phi = level.random.nextDouble() * Math.PI

                    val x = pos.x + cos(theta) * sin(phi) * radius
                    val y = pos.y + cos(phi) * radius
                    val z = pos.z + sin(theta) * sin(phi) * radius

                    level.sendParticles(
                        ParticleTypes.PORTAL,
                        x, y, z,
                        1,
                        0.0, 0.0, 0.0,
                        0.0
                    )
                }

                val entities = level.getEntitiesOfClass(
                    LivingEntity::class.java,
                    AABB(
                        pos.x - radius, pos.y - radius, pos.z - radius,
                        pos.x + radius, pos.y + radius, pos.z + radius
                    )
                )

                if (distance < 3.0) {
                    imaginaryTimer[pokemonId] = time - 1
                    return@forEach
                }

                val hitEntity = entities.any { it != pokemon }
                val hitBlock = !level.isEmptyBlock(BlockPos.containing(pos))

                if (hitEntity || hitBlock ||
                    (target != null && pos.distanceTo(target.position()) < 2.5)
                ) {

                    val explosionPower = 10 // raio base
                    val step = 3

                    for (dx in -explosionPower..explosionPower step step) {
                        for (dz in -explosionPower..explosionPower step step) {

                            val distance = sqrt((dx * dx + dz * dz).toDouble())
                            if (distance > explosionPower) continue

                            level.explode(
                                null,
                                pos.x + dx,
                                pos.y,
                                pos.z + dz,
                                10.0f,
                                Level.ExplosionInteraction.BLOCK
                            )
                        }
                    }

                    applyNukeKnockback(level, pos.x, pos.y, pos.z)

                    imaginaryRunning.remove(pokemonId)
                    imaginaryActive[pokemonId] = false
                    CommandState.activeCommands[pokemonId] = "idle"

                    return@forEach
                }

                entities.forEach {
                    if (it != pokemon) {
                        val pull = pos.subtract(it.position()).normalize()
                        it.deltaMovement = it.deltaMovement.add(pull.scale(0.2))
                    }
                }

                if (elapsed > 160) {
                    imaginaryRunning.remove(pokemonId)
                    imaginaryActive[pokemonId] = false
                    CommandState.activeCommands[pokemonId] = "idle"
                }
            }
        }

        imaginaryTimer[pokemonId] = time - 1
    }

    toRemove.forEach {
        imaginaryActive.remove(it)
        imaginaryTimer.remove(it)
        imaginaryRunning.remove(it)
        imaginaryTarget.remove(it)

        CommandState.activeCommands[it] = "idle"
    }
}

fun spawnSphere(
    level: ServerLevel,
    entity: Mob,
    particle: ParticleOptions,
    radius: Double
) {
    for (i in 0..80) {
        val angle = i * (Math.PI * 2 / 80)

        val x = entity.x + cos(angle) * radius
        val z = entity.z + sin(angle) * radius

        level.sendParticles(
            particle,
            x,
            entity.y + 1.5,
            z,
            1,
            0.0, 0.0, 0.0,
            0.0
        )
    }
}

fun findTarget(level: ServerLevel, pokemon: Mob): LivingEntity? {
    val minRange = 15.0
    val maxRange = 30.0

    val box = pokemon.boundingBox.inflate(maxRange)

    val candidates = level.getEntitiesOfClass(Mob::class.java, box) { mob ->
        mob.isAlive && mob != pokemon
    }

    // Filter minimum distance
    val filtered = candidates.filter {
        val d = it.distanceTo(pokemon)
        d in minRange..maxRange
    }

    if (filtered.isEmpty()) return null

    return filtered.maxByOrNull { it.distanceTo(pokemon) }
}

fun handleFinalJudgment(level: ServerLevel) {
    val toRemove = mutableListOf<UUID>()

    finalJudgmentActive.forEach { (pokemonId, active) ->
        if (!active) return@forEach

        val pokemon = level.getEntity(pokemonId) as? Mob ?: return@forEach
        val time = finalJudgmentTimer.getOrDefault(pokemonId, 0)

        if (time <= 0) {
            pokemon.isInvulnerable = false
            toRemove.add(pokemonId)
            return@forEach
        }

        val elapsed = 120 - time

        if (time == 120) {
            level.server.overworld().setWeatherParameters(0, 600, true, true)

            pokemon.invulnerableTime = 100
            pokemon.isInvulnerable = true
            //val sound = SoundEvent.createVariableRangeEvent(
            //    ResourceLocation("cobblebrain", "finaljudgment_music")
            //)

            //level.playSeededSound(
                //null,
                //pokemon.x,
                //pokemon.y,
                //pokemon.z,
                //sound,
                //SoundSource.RECORDS,
                //7.0f,
                //1.0f,
                //level.random.nextLong()
            //)
        }

        if (elapsed % 40 == 0) {

            // Lightning strike on pokemon itself (heals)
            val lightning = EntityType.LIGHTNING_BOLT.create(level)
            lightning?.moveTo(pokemon.x, pokemon.y, pokemon.z)
            level.addFreshEntity(lightning)

            pokemon.heal(pokemon.maxHealth)

            val range = 20.0
            val box = pokemon.boundingBox.inflate(range)

            val hostiles = level.getEntitiesOfClass(
                Monster::class.java,
                box
            ).filter { it.isAlive }

            val targets = if (hostiles.isNotEmpty()) {
                hostiles.shuffled().take(5)
            } else {
                val passives = level.getEntitiesOfClass(
                    LivingEntity::class.java,
                    box
                ).filter { it.isAlive && it !is Monster && it != pokemon }

                if (passives.isNotEmpty()) {
                    passives.shuffled().take(5)
                } else {
                    emptyList()
                }
            }

            if (targets.isNotEmpty()) {
                targets.forEach { target ->
                    val lightning = EntityType.LIGHTNING_BOLT.create(level)
                    lightning?.moveTo(target.x, target.y, target.z)
                    level.addFreshEntity(lightning)

                    target.hurt(level.damageSources().lightningBolt(), 12f)
                }
            } else {
                // Fallback: random positions
                repeat(5) {
                    val dx = (level.random.nextDouble() - 0.5) * 20
                    val dz = (level.random.nextDouble() - 0.5) * 20

                    val px = pokemon.x + dx
                    val pz = pokemon.z + dz

                    val lightning = EntityType.LIGHTNING_BOLT.create(level)
                    lightning?.moveTo(px, pokemon.y, pz)
                    level.addFreshEntity(lightning)
                }
            }

            // Loud sound
            level.playSound(
                null,
                pokemon.blockPosition(),
                SoundEvents.LIGHTNING_BOLT_THUNDER,
                SoundSource.HOSTILE,
                3.0f,
                1.0f
            )
        }

        finalJudgmentTimer[pokemonId] = time - 1
    }

    toRemove.forEach {
        finalJudgmentActive.remove(it)
        finalJudgmentTimer.remove(it)

        CommandState.activeCommands[it] = "idle"
        announcedStates[it] = "idle"
    }
}
fun handleSSStyle(level: ServerLevel) {
    val toRemove = mutableListOf<UUID>()

    ssStyleActive.forEach { (playerId, active) ->
        if (!active) return@forEach

        val player = level.server.playerList.getPlayer(playerId)

        if (player == null || !player.isAlive) {
            toRemove.add(playerId)
            return@forEach
        }

        if (player.level() != level) {
            return@forEach
        }

        val time = ssStyleTimer.getOrDefault(playerId, 0)

        if (time <= 0) {
            toRemove.add(playerId)
            return@forEach
        }

        val pokemon = level.getEntitiesOfClass(
            PokemonEntity::class.java,
            player.boundingBox.inflate(20.0)
        ).firstOrNull {
            it.pokemon.getOwnerUUID() == player.uuid
        }

        pokemon?.isInvulnerable = true

        val mobs = ssStyleSpawnedMobs.getOrPut(playerId) { mutableSetOf() }

        // =========================
        // INIT (uma vez)
        // =========================
        if (!ssStyleStarted.getOrDefault(playerId, false)) {
            ssStyleStarted[playerId] = true
            ssStyleWave[playerId] = 1
            ssStyleLastReport[playerId] = 0

            level.server.overworld().dayTime = 13000

            //val sound = SoundEvent.createVariableRangeEvent(
                //ResourceLocation("cobblebrain", "ssstyle_music")
            //)

            //player.playNotifySound(sound, SoundSource.RECORDS, 5.0f, 1.0f)

            val enchantRegistry = level.registryAccess()
                .registryOrThrow(Registries.ENCHANTMENT)

            val bow = ItemStack(Items.BOW)
            bow.enchant(enchantRegistry.getHolderOrThrow(Enchantments.POWER), 5)
            bow.enchant(enchantRegistry.getHolderOrThrow(Enchantments.PUNCH), 2)
            bow.enchant(enchantRegistry.getHolderOrThrow(Enchantments.FLAME), 1)
            bow.enchant(enchantRegistry.getHolderOrThrow(Enchantments.INFINITY), 1)
            bow.enchant(enchantRegistry.getHolderOrThrow(Enchantments.UNBREAKING), 3)
            bow.enchant(enchantRegistry.getHolderOrThrow(Enchantments.MULTISHOT), 3)

            player.inventory.setItem(8, bow)
            player.inventory.setItem(0, ItemStack(Items.ARROW, 1))

            val sword = ItemStack(Items.DIAMOND_SWORD)
            sword.enchant(enchantRegistry.getHolderOrThrow(Enchantments.KNOCKBACK), 2)
            sword.enchant(enchantRegistry.getHolderOrThrow(Enchantments.FIRE_ASPECT), 1)
            sword.enchant(enchantRegistry.getHolderOrThrow(Enchantments.SHARPNESS), 5)

            player.addItem(sword)

            player.setItemSlot(EquipmentSlot.CHEST, ItemStack(Items.ELYTRA))

            val fireworks = ItemStack(Items.FIREWORK_ROCKET, 64)
            fireworks.set(DataComponents.FIREWORKS, Fireworks(3, listOf()))

            player.setItemInHand(InteractionHand.OFF_HAND, fireworks.copy())
            repeat(2) { player.addItem(fireworks.copy()) }

            val extra = ItemStack(Items.FIREWORK_ROCKET, 68)
            extra.set(DataComponents.FIREWORKS, Fireworks(3, listOf()))
            player.addItem(extra)
        }

        // SPAWN CONTROLADO
        fun spawnWave(wave: Int) {
            mobs.clear()

            fun spawn(type: EntityType<out Mob>, amount: Int, yOffset: Double) {
                val radius = 35.0

                for (i in 0 until amount) {
                    val angle = (2 * Math.PI / amount) * i

                    val x = player.x + cos(angle) * radius
                    val z = player.z + sin(angle) * radius
                    val y = player.y + yOffset

                    val mob = type.create(level)
                    if (mob != null) {
                        mob.moveTo(x, y, z)
                        mob.addEffect(MobEffectInstance(MobEffects.GLOWING, 200, 0))
                        level.addFreshEntity(mob)
                        mobs.add(mob.uuid)
                    }
                }
            }

            when (wave) {
                1 -> {
                    spawn(EntityType.GHAST, 15, 10.0)
                    spawn(EntityType.PHANTOM, 6, 5.0)
                    sendMessage(
                        player,
                        "WAVE 1",
                        ChatFormatting.RED
                    )
                }

                2 -> {
                    spawn(EntityType.GHAST, 20, 10.0)
                    spawn(EntityType.PHANTOM, 9, 5.0)
                    sendMessage(
                        player,
                        "WAVE 2",
                        ChatFormatting.RED
                    )
                }

                3 -> {
                    spawn(EntityType.GHAST, 3, 10.0)
                    sendMessage(
                        player,
                        "WAVE 3",
                        ChatFormatting.RED
                    )

                    val dragon = EntityType.WITHER.create(level)
                    dragon?.moveTo(player.x, player.y + 30, player.z)
                    dragon?.let { level.addFreshEntity(it) }
                }
                4 -> {
                    spawn(EntityType.GHAST, 20, 10.0)
                    spawn(EntityType.PHANTOM, 9, 5.0)
                    sendMessage(
                        player,
                        "FINAL WAVE",
                        ChatFormatting.RED
                    )
                    val dragon = EntityType.WITHER.create(level)
                    dragon?.moveTo(player.x, player.y + 30, player.z)
                    dragon?.let { level.addFreshEntity(it) }
                }
            }
        }

        if (mobs.isEmpty()) {
            val wave = ssStyleWave.getOrDefault(playerId, 1)
            spawnWave(wave)
        }

        val iterator = mobs.iterator()

        while (iterator.hasNext()) {
            val uuid = iterator.next()
            val entity = level.getEntity(uuid) as? LivingEntity

            if (entity == null || !entity.isAlive) {
                iterator.remove()

                if (entity?.lastHurtByMob?.uuid == player.uuid) {
                    ssStyleKills[playerId] =
                        ssStyleKills.getOrDefault(playerId, 0) + 1
                }
            }
        }

        if (player.isUsingItem && player.useItem.item is BowItem) {

            val used = player.ticksUsingItem

            if (used >= 12) { // adjust here
                player.releaseUsingItem()
            }
        }

        // ADVANCE BY GHAST
        var ghastAlive = false

        for (uuid in mobs) {
            val entity = level.getEntity(uuid)

            if (entity is Ghast && entity.isAlive) {
                ghastAlive = true
                break
            }
        }

        if (!ghastAlive) {
            val currentWave = ssStyleWave.getOrDefault(playerId, 1)

            if (currentWave < 4) {
                ssStyleWave[playerId] = currentWave + 1
                mobs.clear()
            }
        }

        // STYLE (30s)
        val tick = ssStyleLastReport.getOrDefault(playerId, 0) + 1
        ssStyleLastReport[playerId] = tick

        if (tick % 600 == 0) {
            val kills = ssStyleKills.getOrDefault(playerId, 0)

            player.sendSystemMessage(
                Component.literal("STYLE: $kills")
            )
        }

        val duration = 20 * 230

        player.addEffect(MobEffectInstance(MobEffects.MOVEMENT_SPEED, duration, 7))
        player.addEffect(MobEffectInstance(MobEffects.JUMP, duration, 4))
        player.addEffect(MobEffectInstance(MobEffects.DAMAGE_RESISTANCE, duration, 1))
        player.addEffect(MobEffectInstance(MobEffects.DIG_SPEED, duration, 4))

        ssStyleTimer[playerId] = time - 1
    }

    // CLEANUP
    toRemove.forEach { id ->
        val player = level.server.playerList.getPlayer(id)

        val pokemon = player?.let {
            level.getEntitiesOfClass(
                PokemonEntity::class.java,
                it.boundingBox.inflate(20.0)
            ).firstOrNull { p ->
                p.pokemon.getOwnerUUID() == id
            }
        }

        pokemon?.isInvulnerable = false

        ssStyleActive.remove(id)
        ssStyleTimer.remove(id)
        ssStyleKills.remove(id)
        ssStyleWave.remove(id)
        ssStyleSpawnedMobs.remove(id)
        ssStyleStarted.remove(id)
        ssStyleLastReport.remove(id)

        CommandState.activeCommands[id] = "idle"
        announcedStates[id] = "idle"
    }
}