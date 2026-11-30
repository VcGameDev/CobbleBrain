package vito.cobblebrain.social

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

object PlayerNicknameManager {
    private val nicknames = ConcurrentHashMap<UUID, String>()
    private val interactionRadii = ConcurrentHashMap<UUID, Double>()
    private val chatListenDistances = ConcurrentHashMap<UUID, Int>()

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

    fun clearPlayer(uuid: UUID) {
        nicknames.remove(uuid)
        interactionRadii.remove(uuid)
        chatListenDistances.remove(uuid)
    }

    fun clearAll() {
        nicknames.clear()
        interactionRadii.clear()
        chatListenDistances.clear()
    }
}
