package vito.cobblebrain.social

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

object PlayerNicknameManager {
    private val nicknames = ConcurrentHashMap<UUID, String>()
    private val interactionRadii = ConcurrentHashMap<UUID, Double>()
    private val chatListenDistances = ConcurrentHashMap<UUID, Int>()
    private val dialogueOnBattleByPlayer = ConcurrentHashMap<UUID, Boolean>()
    private val dialogueOnDamageByPlayer = ConcurrentHashMap<UUID, Boolean>()
    private val maxInteractionSavesByPlayer = ConcurrentHashMap<UUID, Int>()

    const val DEFAULT_DIALOGUE_ON_BATTLE = true
    const val DEFAULT_DIALOGUE_ON_DAMAGE = false
    const val DEFAULT_MAX_INTERACTION_SAVES = 3
    const val MIN_MAX_INTERACTION_SAVES = 0
    const val MAX_MAX_INTERACTION_SAVES = 50

    const val DEFAULT_INTERACTION_RADIUS = 10.0
    const val MIN_INTERACTION_RADIUS = 2.0
    const val MAX_INTERACTION_RADIUS = 30.0

    const val DEFAULT_CHAT_LISTEN_DISTANCE = 8
    const val MIN_CHAT_LISTEN_DISTANCE = 0
    const val MAX_CHAT_LISTEN_DISTANCE = 80

    fun set(uuid: UUID, nickname: String) {
        nicknames[uuid] = nickname
    }

    fun get(uuid: UUID, fallback: String): String {
        val nickname = nicknames[uuid]
        return if (nickname.isNullOrBlank()) fallback else nickname
    }

    fun setInteractionRadius(uuid: UUID, radius: Double) {
        val safeRadius = if (radius.isFinite()) {
            radius.coerceIn(MIN_INTERACTION_RADIUS, MAX_INTERACTION_RADIUS)
        } else {
            DEFAULT_INTERACTION_RADIUS
        }
        interactionRadii[uuid] = safeRadius
    }

    fun getInteractionRadius(uuid: UUID): Double {
        return interactionRadii[uuid] ?: DEFAULT_INTERACTION_RADIUS
    }

    fun setChatListenDistance(uuid: UUID, distance: Int) {
        chatListenDistances[uuid] = distance.coerceIn(MIN_CHAT_LISTEN_DISTANCE, MAX_CHAT_LISTEN_DISTANCE)
    }

    fun getChatListenDistance(uuid: UUID): Int {
        return chatListenDistances[uuid] ?: DEFAULT_CHAT_LISTEN_DISTANCE
    }

    fun setDialogueTriggers(uuid: UUID, dialogueOnBattle: Boolean, dialogueOnDamage: Boolean) {
        dialogueOnBattleByPlayer[uuid] = dialogueOnBattle
        dialogueOnDamageByPlayer[uuid] = dialogueOnDamage
    }

    fun isDialogueOnBattleEnabled(uuid: UUID): Boolean {
        return dialogueOnBattleByPlayer[uuid] ?: DEFAULT_DIALOGUE_ON_BATTLE
    }

    fun isDialogueOnDamageEnabled(uuid: UUID): Boolean {
        return dialogueOnDamageByPlayer[uuid] ?: DEFAULT_DIALOGUE_ON_DAMAGE
    }

    fun setMaxInteractionSaves(uuid: UUID, count: Int) {
        maxInteractionSavesByPlayer[uuid] = count.coerceIn(MIN_MAX_INTERACTION_SAVES, MAX_MAX_INTERACTION_SAVES)
    }

    fun getMaxInteractionSaves(uuid: UUID): Int {
        return maxInteractionSavesByPlayer[uuid] ?: DEFAULT_MAX_INTERACTION_SAVES
    }

    fun clearPlayer(uuid: UUID) {
        nicknames.remove(uuid)
        interactionRadii.remove(uuid)
        chatListenDistances.remove(uuid)
        dialogueOnBattleByPlayer.remove(uuid)
        dialogueOnDamageByPlayer.remove(uuid)
        maxInteractionSavesByPlayer.remove(uuid)
    }

    fun clearAll() {
        nicknames.clear()
        interactionRadii.clear()
        chatListenDistances.clear()
        dialogueOnBattleByPlayer.clear()
        dialogueOnDamageByPlayer.clear()
        maxInteractionSavesByPlayer.clear()
    }
}
