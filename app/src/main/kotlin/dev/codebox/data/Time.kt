package dev.codebox.data

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val fmt = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm")

/** GitHub ISO-8601 (UTC) -> device local date and time. */
fun localTime(iso: String): String =
    runCatching { fmt.format(Instant.parse(iso).atZone(ZoneId.systemDefault())) }.getOrDefault(iso)
