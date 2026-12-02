package uk.co.clearpath360.tagbench

import android.content.Context
import java.io.File

/** History, presets and settings live in data.json, owned by the app screens. */
object Store {
    private val lock = Any()
    private fun dataFile(c: Context) = File(c.filesDir, "data.json")

    fun load(c: Context): String = synchronized(lock) {
        val f = dataFile(c)
        if (f.exists()) f.readText() else ""
    }

    fun save(c: Context, s: String) = synchronized(lock) {
        val tmp = File(c.filesDir, "data.json.tmp")
        tmp.writeText(s)
        tmp.renameTo(dataFile(c))
    }
}
