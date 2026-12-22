package com.vaultlog.redact

/** Copy of an exception whose message, or a cause's message, contained redacted text. */
internal class RedactedException(message: String, cause: Throwable?) : Exception(message, cause)

private const val MAX_CAUSES = 20

/** This exception if [redact] changes no message in its cause chain, else a redacted copy. */
internal fun Throwable.redactedWith(redact: (String) -> String): Throwable {
    val chain = generateSequence(this) { it.cause }.take(MAX_CAUSES).toList()
    if (chain.all { e -> e.localizedMessage.let { it == null || redact(it) == it } }) return this
    return chain.foldRight(null as Throwable?) { e, cause ->
        val message = e.localizedMessage?.let { ": ${redact(it)}" }.orEmpty()
        RedactedException(e.javaClass.name + message, cause).apply { stackTrace = e.stackTrace }
    } ?: this
}
