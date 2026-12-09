package de.cleartube.app.data

import android.content.Context
import de.cleartube.app.net.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File
import java.io.IOException

/** Eine bei YouTube verfügbare Untertitelspur. key = Sprache (+ ".auto" bei automatisch erzeugt). */
data class SubTrack(val key: String, val name: String, val url: String, val auto: Boolean)

/** Ein eingeblendeter Untertitel-Text von start bis end (Millisekunden). */
data class Cue(val start: Long, val end: Long, val text: String)

object Subtitles {
    /** Sprachen, in die YouTube automatisch übersetzen kann (Auswahl). */
    val TRANSLATE = listOf("de" to "Deutsch", "en" to "Englisch", "tr" to "Türkisch")

    private fun dir(ctx: Context) = File(ctx.filesDir, "subs").also { it.mkdirs() }

    /** Spec: "en" = Spur direkt, "en>de" = Spur "en" automatisch nach Deutsch übersetzt. */
    fun file(ctx: Context, jobId: Long, spec: String) =
        File(dir(ctx), "${jobId}_${spec.replace('>', '-')}.vtt")

    /** Bereits gespeicherte Untertitel eines Downloads (Spec-Namen). */
    fun saved(ctx: Context, jobId: Long): List<String> =
        dir(ctx).listFiles { f -> f.name.startsWith("${jobId}_") && f.name.endsWith(".vtt") }
            ?.map { it.name.removePrefix("${jobId}_").removeSuffix(".vtt").replace('-', '>') }
            ?.sorted().orEmpty()

    fun deleteFor(ctx: Context, jobId: Long) {
        dir(ctx).listFiles { f -> f.name.startsWith("${jobId}_") }?.forEach { it.delete() }
    }

    /** Beste Ausgangsspur für Übersetzungen: von Hand erstellte vor automatischen. */
    fun best(tracks: List<SubTrack>): SubTrack? = tracks.firstOrNull { !it.auto } ?: tracks.firstOrNull()

    fun langName(tag: String): String =
        TRANSLATE.firstOrNull { it.first == tag }?.second
            ?: runCatching { java.util.Locale.forLanguageTag(tag).getDisplayLanguage(java.util.Locale.GERMAN) }
                .getOrNull()?.takeIf { it.isNotBlank() } ?: tag

    /** Lesbare Bezeichnung einer Spec, z. B. "Englisch (automatisch)" oder "Englisch → Deutsch". */
    fun label(spec: String): String {
        val (src, tgt) = spec.split('>').let { it[0] to it.getOrNull(1) }
        val auto = src.endsWith(".auto")
        val srcName = langName(src.removeSuffix(".auto")) + if (auto) " (automatisch)" else ""
        return if (tgt != null) "$srcName → ${langName(tgt)}" else srcName
    }

    fun urlFor(tracks: List<SubTrack>, spec: String): String? {
        val parts = spec.split('>')
        val track = tracks.firstOrNull { it.key == parts[0] } ?: return null
        var u = track.url.replace(Regex("&fmt=[^&]*"), "") + "&fmt=vtt"
        if (parts.size > 1) u = u.replace(Regex("&tlang=[^&]*"), "") + "&tlang=${parts[1]}"
        return u
    }

    suspend fun download(url: String): String = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(url).header("Accept-Language", "de,en;q=0.8").build()
        Http.client.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw IOException("Untertitel nicht abrufbar (HTTP ${r.code})")
            val text = r.body?.string().orEmpty()
            if (!text.trimStart('﻿', ' ', '\n').startsWith("WEBVTT")) throw IOException("YouTube lieferte keine Untertitel")
            text
        }
    }

    /** Lädt eine Spec aus der Spurenliste und speichert sie für den Download. */
    suspend fun fetchAndSave(ctx: Context, jobId: Long, tracks: List<SubTrack>, spec: String) {
        val url = urlFor(tracks, spec) ?: throw IOException("Spur nicht gefunden: $spec")
        file(ctx, jobId, spec).writeText(download(url))
    }

    // ------------------------------------------------------------ WebVTT lesen

    private val TIME = Regex("""(?:(\d+):)?(\d{1,2}):(\d{2})[.,](\d{1,3})""")
    private val TAG = Regex("<[^>]*>")

    private fun ms(m: MatchResult): Long {
        val (h, mi, s, f) = m.destructured
        return (h.ifEmpty { "0" }.toLong() * 3600 + mi.toLong() * 60 + s.toLong()) * 1000 + f.padEnd(3, '0').toLong()
    }

    fun parse(vtt: String): List<Cue> {
        val cues = ArrayList<Cue>()
        val lines = vtt.replace("\r", "").split('\n')
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            if (line.contains("-->")) {
                val times = TIME.findAll(line).toList()
                if (times.size >= 2) {
                    val start = ms(times[0]); val end = ms(times[1])
                    val text = ArrayList<String>()
                    i++
                    while (i < lines.size && lines[i].isNotBlank()) {
                        val t = TAG.replace(lines[i], "").replace("&nbsp;", " ").replace("&amp;", "&")
                            .replace("&lt;", "<").replace("&gt;", ">").trim()
                        if (t.isNotEmpty()) text += t
                        i++
                    }
                    val joined = text.joinToString("\n")
                    // Automatische Untertitel wiederholen die Vorzeile; Doppelte zusammenführen
                    if (joined.isNotEmpty()) {
                        val prev = cues.lastOrNull()
                        if (prev != null && prev.text == joined && start <= prev.end + 50) {
                            cues[cues.size - 1] = prev.copy(end = maxOf(prev.end, end))
                        } else cues += Cue(start, end, joined)
                    }
                    continue
                }
            }
            i++
        }
        return cues.sortedBy { it.start }
    }

    /** Text zur Position, oder null. */
    fun at(cues: List<Cue>, posMs: Long): String? {
        if (cues.isEmpty()) return null
        var lo = 0; var hi = cues.size - 1; var found = -1
        while (lo <= hi) {
            val mid = (lo + hi) / 2
            if (cues[mid].start <= posMs) { found = mid; lo = mid + 1 } else hi = mid - 1
        }
        // Überlappende Zeilen: von der gefundenen rückwärts die erste, die noch läuft
        var k = found
        while (k >= 0 && k > found - 4) {
            if (posMs < cues[k].end) return cues[k].text
            k--
        }
        return null
    }
}
