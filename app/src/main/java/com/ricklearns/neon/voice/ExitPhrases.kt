package com.ricklearns.neon.voice

private val apostrophes = Regex("['‘’ʼ]")
private val separators = Regex("[\\p{P}\\s\\p{Z}]+")
private fun normalize(text: String) =
    text.lowercase().replace(apostrophes, "").replace(separators, " ").trim()

private val exits = setOf(
    "thanks", "thank you", "okay thanks", "alright thanks", "done", "im done", "were done",
    "thats all", "thats it", "all good", "im good", "were good", "close", "close it", "exit",
    "goodbye", "bye", "stop", "stop listening", "cancel", "never mind", "dismiss", "turn off", "go to sleep",
)
private val screenshots = setOf("screenshot that", "take a screenshot", "save that", "save screenshot", "screenshot this")

fun isExitPhrase(text: String) = normalize(text) in exits
fun isScreenshotRequest(text: String) = normalize(text) in screenshots
