package vito.cobblebrain.client

import java.util.concurrent.CompletableFuture

object AIClientHandler {
    private fun createHandler() = AIHandler()

    fun sendPrompt(prompt: String, requestId: String = CobblebrainClientCommon.activeRequestId): CompletableFuture<String> {
        return CompletableFuture.supplyAsync {
            try {
                val handler = createHandler()
                handler.respostaNormal(prompt, requestId)
            } catch (e: Exception) {
                val err = "!Error! Failed to generate AI response: ${e.message}"
                CobblebrainClientCommon.sendToServer?.invoke(err, requestId)
                err
            }
        }
    }

    fun executeMemoryRetrieval(playerMessage: String, candidateMemories: List<String>): CompletableFuture<String> {
        return CompletableFuture.supplyAsync {
            try {
                val handler = createHandler()
                handler.executeMemoryRetrieval(playerMessage, candidateMemories)
            } catch (e: Exception) {
                "NO_MEMORY"
            }
        }
    }

    fun sendSummaryPrompt(contextData: String, requestId: String = CobblebrainClientCommon.activeRequestId): CompletableFuture<Unit> {
        return CompletableFuture.supplyAsync {
            try {
                val handler = createHandler()
                handler.generateSessionSummary(contextData, requestId)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    fun sendBackgroundPrompt(prompt: String): CompletableFuture<String> {
        return CompletableFuture.supplyAsync {
            try {
                val handler = createHandler()
                handler.generateBackgroundState(prompt)
            } catch (e: Exception) {
                "Background state evaluation error: ${e.message}"
            }
        }
    }

    fun sendStandalonePrompt(prompt: String, systemOverride: String): CompletableFuture<String> {
        return CompletableFuture.supplyAsync {
            try {
                val handler = createHandler()
                handler.generateStandaloneText(prompt, systemOverride)
            } catch (e: Exception) {
                "!Error! ${e.message}"
            }
        }
    }
}

