package vito.cobblebrain.client

import net.neoforged.bus.api.SubscribeEvent
import net.neoforged.neoforge.client.event.ClientTickEvent
import net.neoforged.neoforge.common.NeoForge
import vito.cobblebrain.network.CobblebrainNetworkingNeoForge
import vito.cobblebrain.network.CobblebrainPayloads

object CobblebrainClientRuntimeNeoForge {
    // STATE
    private var waitingResponse = false
    private var waitTicks = 0

    fun init() {
        CobblebrainClientCommon.sendToServer = { response, requestId ->
            CobblebrainNetworkingNeoForge.sendToServer(response, requestId)
        }

        CobblebrainClientCommon.sendBackgroundToServer = { response, requestId ->
            CobblebrainNetworkingNeoForge.sendBackgroundToServer(response, requestId)
        }

        CobblebrainClientCommon.callTeamAction = { action ->
            CobblebrainNetworkingNeoForge.sendActionToServer(action)
        }

        CobblebrainClientCommon.sendNicknameToServer = { nickname ->
            if (net.minecraft.client.Minecraft.getInstance().player != null) {
                net.neoforged.neoforge.network.PacketDistributor.sendToServer(
                    CobblebrainPayloads.PlayerNicknamePayload(nickname)
                )
            }
        }

        CobblebrainClientCommon.sendInteractionRadiusToServer = { radius ->
            if (net.minecraft.client.Minecraft.getInstance().player != null) {
                net.neoforged.neoforge.network.PacketDistributor.sendToServer(
                    CobblebrainPayloads.PlayerInteractionRadiusPayload(radius)
                )
            }
        }

        CobblebrainClientCommon.sendChatListenDistanceToServer = { distance ->
            if (net.minecraft.client.Minecraft.getInstance().player != null) {
                net.neoforged.neoforge.network.PacketDistributor.sendToServer(
                    CobblebrainPayloads.PlayerChatListenDistancePayload(distance)
                )
            }
        }

        CobblebrainClientCommon.sendDialogueTriggersToServer = { dialogueOnBattle, dialogueOnDamage ->
            if (net.minecraft.client.Minecraft.getInstance().player != null) {
                net.neoforged.neoforge.network.PacketDistributor.sendToServer(
                    CobblebrainPayloads.PlayerDialogueTriggersPayload(dialogueOnBattle, dialogueOnDamage)
                )
            }
        }

        CobblebrainClientCommon.sendMaxInteractionSavesToServer = { count ->
            if (net.minecraft.client.Minecraft.getInstance().player != null) {
                net.neoforged.neoforge.network.PacketDistributor.sendToServer(
                    CobblebrainPayloads.PlayerMaxInteractionSavesPayload(count)
                )
            }
        }

        CobblebrainClientCommon.sendOfflineSettingsToServer = { offlineMode, offlineTalkMode ->
            if (net.minecraft.client.Minecraft.getInstance().player != null) {
                net.neoforged.neoforge.network.PacketDistributor.sendToServer(
                    CobblebrainPayloads.OfflineSettingsPayload(offlineMode, offlineTalkMode)
                )
            }
        }

        CobblebrainClientCommon.sendRequestPromptWithMemory = { memoryText ->
            if (net.minecraft.client.Minecraft.getInstance().player != null) {
                CobblebrainNetworkingNeoForge.sendRequestPromptWithMemory(memoryText)
            }
        }

        CobblebrainClientCommon.sendVoiceInputToServer = { text ->
            if (net.minecraft.client.Minecraft.getInstance().player != null) {
                CobblebrainNetworkingNeoForge.sendVoiceInputToServer(text)
            }
        }
        PingClient.sendPingToServer = { pos, direction ->

            if (
                net.minecraft.client.Minecraft
                    .getInstance()
                    .player != null
            ) {

                net.neoforged.neoforge.network.PacketDistributor
                    .sendToServer(
                        CobblebrainPayloads.PingPayload(
                            pos,
                            direction
                        )
                    )
            }
        }

        StoryControlClient.sendControlRequest = { payload ->
            if (net.minecraft.client.Minecraft.getInstance().player != null) {
                net.neoforged.neoforge.network.PacketDistributor.sendToServer(payload)
            }
        }

        KeyInputClientManager.sendResultPayload = { payload ->
            if (net.minecraft.client.Minecraft.getInstance().player != null) {
                net.neoforged.neoforge.network.PacketDistributor.sendToServer(payload)
            }
        }

        DialogueHudOverlay.onAdvanceCallback = { instId, nodeId ->
            if (net.minecraft.client.Minecraft.getInstance().player != null) {
                net.neoforged.neoforge.network.PacketDistributor.sendToServer(
                    CobblebrainPayloads.AdvanceAIDialoguePayload(instId, nodeId)
                )
            }
        }

        NeoForge.EVENT_BUS.register(this)
    }

    @Suppress("unused")
    fun markWaiting() {
        waitingResponse = true
        waitTicks = 0
    }

    fun markResponseReceived() {
        waitingResponse = false
    }

    @Suppress("unused", "UNUSED_PARAMETER")
    @SubscribeEvent
    fun onClientTick(event: ClientTickEvent.Post) {
        if (!waitingResponse) return

        waitTicks++

        if (waitTicks >= 60) {
            waitingResponse = false
            println("Cobblebrain NÃO RECEBEU PAYLOAD (timeout)")
        }
    }
}