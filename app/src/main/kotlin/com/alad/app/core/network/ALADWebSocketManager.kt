package com.alad.app.core.network

import android.util.Base64
import android.util.Log
import okhttp3.*
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject

class ALADWebSocketManager(private val client: OkHttpClient) {
    private var webSocket: WebSocket? = null
    var onBinaryMessageReceived: ((ByteArray) -> Unit)? = null
    var onTextMessageReceived: ((String) -> Unit)? = null
    var onSourceTextReceived: ((String) -> Unit)? = null
    var onTurnComplete: (() -> Unit)? = null
    var onStatusChanged: ((String) -> Unit)? = null

    companion object {
        private const val TAG = "ALADWebSocketManager"
        private const val GEMINI_WS_URL = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
    }

    private var isSetupComplete = false
    private var currentVoicePersona = "AUTO"
    private var currentDubbingMode = "HYBRID"
    private var currentTargetDialect = ""
    private var currentUnfilteredMode = true

    fun connect(
        apiKey: String,
        sourceLang: String,
        targetLang: String,
        voicePersona: String = "AUTO",
        dubbingMode: String = "HYBRID",
        targetDialect: String = "",
        unfilteredMode: Boolean = true
    ) {
        currentVoicePersona = "AUTO"
        currentDubbingMode = dubbingMode
        currentTargetDialect = targetDialect
        currentUnfilteredMode = unfilteredMode
        val finalUrl = "$GEMINI_WS_URL?key=$apiKey"
        val request = Request.Builder().url(finalUrl).build()
        isSetupComplete = false

        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (webSocket !== this@ALADWebSocketManager.webSocket) return
                Log.d(TAG, "Connected to Gemini Live API")
                onStatusChanged?.invoke("Connected")
                sendGeminiSetup(targetLang, currentVoicePersona, currentDubbingMode, currentTargetDialect, currentUnfilteredMode)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (webSocket !== this@ALADWebSocketManager.webSocket) return
                try {
                    val json = JSONObject(text)

                    if (json.has("serverContent") || json.has("server_content")) {
                        val serverContent = json.optJSONObject("serverContent") ?: json.optJSONObject("server_content")
                        if (serverContent != null) {
                            // 1. Output transcription: translated text for live subtitles
                            val outputTranscription = serverContent.optJSONObject("outputTranscription")
                                ?: serverContent.optJSONObject("output_transcription")
                            if (outputTranscription != null) {
                                val translatedText = outputTranscription.optString("text", "")
                                if (translatedText.isNotEmpty()) {
                                    Log.d(TAG, "Live subtitle output: $translatedText")
                                    onTextMessageReceived?.invoke(translatedText)
                                }
                            }

                            // 2. Input transcription: source speech transcript
                            val inputTranscription = serverContent.optJSONObject("inputTranscription")
                                ?: serverContent.optJSONObject("input_transcription")
                            if (inputTranscription != null) {
                                val sourceText = inputTranscription.optString("text", "")
                                if (sourceText.isNotEmpty()) {
                                    Log.d(TAG, "Source speech input: $sourceText")
                                    onSourceTextReceived?.invoke(sourceText)
                                }
                            }

                            // 3. Model turn parts: audio PCM chunks & optional text parts
                            val modelTurn = serverContent.optJSONObject("modelTurn") ?: serverContent.optJSONObject("model_turn")
                            val parts = modelTurn?.optJSONArray("parts")
                            if (parts != null) {
                                for (i in 0 until parts.length()) {
                                    val part = parts.getJSONObject(i)

                                    if (part.has("text")) {
                                        val textDelta = part.optString("text", "")
                                        if (textDelta.isNotEmpty()) {
                                            Log.d(TAG, "Part text: $textDelta")
                                            onTextMessageReceived?.invoke(textDelta)
                                        }
                                    }

                                    val inlineData = part.optJSONObject("inlineData") ?: part.optJSONObject("inline_data")
                                    if (inlineData != null) {
                                        val base64Data = inlineData.getString("data")
                                        val audioBytes = Base64.decode(base64Data, Base64.DEFAULT)
                                        onBinaryMessageReceived?.invoke(audioBytes)
                                    }
                                }
                            }

                            // 4. Check for turn completion
                            val turnComplete = serverContent.optBoolean("turnComplete", false)
                                || serverContent.optBoolean("turn_complete", false)
                            if (turnComplete) {
                                Log.d(TAG, "Turn complete from Gemini Live API")
                                onTurnComplete?.invoke()
                            }
                        }
                    } else if (json.has("setupComplete") || json.has("setup_complete")) {
                        isSetupComplete = true
                        Log.d(TAG, "Gemini Setup Complete - Ready for audio streaming")
                        onStatusChanged?.invoke("Gemini Ready")
                    } else if (json.has("error")) {
                        val errMessage = json.getJSONObject("error").optString("message", "Unknown error")
                        Log.e(TAG, "API Error: $errMessage")
                        onStatusChanged?.invoke("Error: $errMessage")
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error parsing message", e)
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (webSocket !== this@ALADWebSocketManager.webSocket) return
                val text = bytes.utf8()
                onMessage(webSocket, text)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                if (webSocket !== this@ALADWebSocketManager.webSocket) return
                isSetupComplete = false
                Log.d(TAG, "Closing: $code $reason")
                onStatusChanged?.invoke("Disconnected: $reason")
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (webSocket !== this@ALADWebSocketManager.webSocket) return
                isSetupComplete = false
                Log.e(TAG, "WebSocket error", t)
                onStatusChanged?.invoke("Error: ${t.message}")
            }
        })
    }

    private fun sendGeminiSetup(
        targetLang: String,
        voicePersona: String,
        dubbingMode: String,
        targetDialect: String,
        unfilteredMode: Boolean
    ) {
        val targetLangCode = targetLang.split("-")[0]

        val languageInstruction = if (targetLangCode == "ar") {
            if (targetDialect == "iraqi") {
                "Translate 100% exclusively into pure Iraqi Arabic dialect (اللهجة العراقية البغدادية المحكية). Every single word, pronoun, verb conjugation, and expression MUST be authentic spoken Iraqi (such as: شنو، هسه، ماكو، هيج، علمود، ليش، شلونك، گال، چان، أگدر، كلش، هوايه، مو، دير بالك، فدوة). NEVER use Modern Standard Arabic (الفصحى) words or grammar, and NEVER use Egyptian, Levantine, Gulf, or Maghrebi words. Not a single non-Iraqi word is allowed."
            } else {
                "Translate exclusively into formal Modern Standard Arabic (الفصحى). Use correct classical and contemporary formal grammar, vocabulary, and spelling. Never use Egyptian, Iraqi, Levantine, Gulf, Maghrebi, or any other colloquial dialect. Avoid slang, regional idioms, and spoken dialect expressions. Do not mix dialects."
            }
        } else {
            "Translate into clear, neutral, standard $targetLangCode. Avoid slang, colloquialisms, regional dialects, and informal expressions."
        }

        val fidelityInstruction = if (unfilteredMode) {
            "CRITICAL TRANSLATION FIDELITY: Act as a strictly faithful, uncensored movie and dialogue translator. Translate every single word, slang term, profanity, insult, vulgarity, crude joke, and adult or sexual expression literally and faithfully into the target language/dialect with the exact same raw meaning, bluntness, and emotional intensity as the original speaker. NEVER censor, sanitize, soften, euphemize, skip, or alter any word."
        } else {
            "Preserve meaning and names accurately."
        }

        val voiceInstruction = "VOICE ADAPTATION: Automatically detect the original speaker's gender and vocal character (male or female, young or mature) from the incoming audio, and dynamically adapt your spoken vocal tone, pitch, cadence, and delivery to match that speaker naturally (masculine tone for male speakers, feminine tone for female speakers)."

        val setupPayload = JSONObject().apply {
            put("setup", JSONObject().apply {
                put("model", "models/gemini-3.5-live-translate-preview")
                put("generationConfig", JSONObject().apply {
                    put("responseModalities", JSONArray().put("AUDIO"))

                    put("translationConfig", JSONObject().apply {
                        put("targetLanguageCode", targetLangCode)
                        put("echoTargetLanguage", true)
                    })
                })

                put("systemInstruction", JSONObject().apply {
                    put("parts", JSONArray().put(JSONObject().apply {
                        put(
                            "text",
                            "You are an expert real-time translator and live audio dubber. $languageInstruction $fidelityInstruction $voiceInstruction Deliver partial translated text as soon as each meaningful phrase is recognized; do not wait for the full sentence. Maintain natural pacing and high clarity."
                        )
                    }))
                })

                // Direct children of BidiGenerateContentSetup according to Google Gemini Live API specification
                put("inputAudioTranscription", JSONObject())
                put("outputAudioTranscription", JSONObject())
                put("sessionResumption", JSONObject().apply {
                    put("handle", JSONObject.NULL)
                })
            })
        }
        Log.d(TAG, "Gemini Live setup: dialect=$targetDialect, unfiltered=$unfilteredMode, voice=AUTO")
        webSocket?.send(setupPayload.toString())
    }

    fun sendAudioData(pcmData: ByteArray) {
        if (!isSetupComplete) return
        sendAudioNow(Base64.encodeToString(pcmData, Base64.NO_WRAP))
    }

    private fun sendAudioNow(base64Audio: String) {
        val socket = webSocket ?: return
        if (socket.queueSize() > 256 * 1024L) return
        val inputPayload = JSONObject().apply {
            put("realtimeInput", JSONObject().apply {
                put("audio", JSONObject().apply {
                    put("mimeType", "audio/pcm;rate=16000")
                    put("data", base64Audio)
                })
            })
        }
        socket.send(inputPayload.toString())
    }

    fun disconnect() {
        isSetupComplete = false
        val oldSocket = webSocket
        webSocket = null
        oldSocket?.close(1000, "User requested stop")
        onStatusChanged?.invoke("Disconnected")
    }
}
