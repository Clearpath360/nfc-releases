package uk.co.clearpath360.tagbench

import android.net.Uri
import android.nfc.FormatException
import android.nfc.NdefMessage
import android.nfc.NdefRecord
import android.nfc.Tag
import android.nfc.TagLostException
import android.nfc.tech.IsoDep
import android.nfc.tech.MifareClassic
import android.nfc.tech.MifareUltralight
import android.nfc.tech.Ndef
import android.nfc.tech.NdefFormatable
import android.nfc.tech.NfcA
import android.nfc.tech.NfcB
import android.nfc.tech.NfcF
import android.nfc.tech.NfcV
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.nio.charset.Charset

/** Everything that talks to a tag. Runs on the NFC thread, never the UI thread. */
object NfcCore {

    // ---------- helpers ----------
    fun hex(b: ByteArray?, sep: String = ""): String =
        b?.joinToString(sep) { "%02X".format(it.toInt() and 0xFF) } ?: ""

    private fun u16(b: ByteArray, i: Int) = ((b[i].toInt() and 0xFF) shl 8) or (b[i + 1].toInt() and 0xFF)

    private fun friendlyError(e: Exception): String = when (e) {
        is TagLostException -> "The tag moved away. Hold it still against the phone and try again."
        is FormatException -> "The data on this tag is damaged or not standard."
        is IOException -> "Lost contact with the tag. Hold it still and try again."
        is IllegalArgumentException -> e.message ?: "Something in the record is not valid."
        else -> e.message ?: e.javaClass.simpleName
    }

    // ---------- reading ----------
    private data class Chip(val name: String, val pages: Int, val userBytes: Int)

    /** GET_VERSION (0x60) identifies NTAG and Ultralight EV1 chips. Older chips don't answer. */
    private fun chipFromVersion(v: ByteArray): Chip? {
        if (v.size < 8) return null
        val vendor = v[1].toInt() and 0xFF
        val product = v[2].toInt() and 0xFF
        val storage = v[6].toInt() and 0xFF
        if (vendor != 0x04) return null
        if (product == 0x04) return when (storage) {
            0x0B -> Chip("NXP NTAG210", 20, 48)
            0x0E -> Chip("NXP NTAG212", 41, 128)
            0x0F -> Chip("NXP NTAG213", 45, 144)
            0x11 -> Chip("NXP NTAG215", 135, 504)
            0x13 -> Chip("NXP NTAG216", 231, 888)
            else -> Chip("NXP NTAG (unknown size)", 0, 0)
        }
        if (product == 0x03) return when (storage) {
            0x0B -> Chip("NXP MIFARE Ultralight EV1 (MF0UL11)", 20, 48)
            0x0E -> Chip("NXP MIFARE Ultralight EV1 (MF0UL21)", 41, 128)
            else -> Chip("NXP MIFARE Ultralight EV1", 0, 0)
        }
        return null
    }

    fun read(tag: Tag): JSONObject {
        val o = JSONObject()
        val notes = JSONArray()
        o.put("action", "read")
        o.put("uid", hex(tag.id, ":"))
        val techs = tag.techList.map { it.substringAfterLast('.') }
        o.put("techs", JSONArray(techs))
        val details = JSONArray()
        fun d(label: String, value: Any?) { if (value != null && value.toString().isNotEmpty()) details.put(JSONObject().put("k", label).put("v", value.toString())) }

        var chip: Chip? = null
        var sak = -1

        NfcA.get(tag)?.let { a ->
            sak = a.sak.toInt() and 0xFF
            d("Standard", "ISO 14443-3A (NFC-A)")
            d("ATQA", hex(a.atqa, " "))
            d("SAK", "0x%02X".format(sak))
            d("Max transceive", "${a.maxTransceiveLength} bytes")
            if (techs.contains("MifareUltralight")) {
                try {
                    a.connect()
                    chip = chipFromVersion(a.transceive(byteArrayOf(0x60)))
                } catch (e: Exception) { /* older chips don't answer GET_VERSION */ }
                finally { try { a.close() } catch (e: Exception) {} }
            }
        }
        NfcB.get(tag)?.let { b ->
            d("Standard", "ISO 14443-3B (NFC-B)")
            d("Application data", hex(b.applicationData, " "))
            d("Protocol info", hex(b.protocolInfo, " "))
        }
        NfcF.get(tag)?.let { f ->
            d("Standard", "JIS 6319-4 (NFC-F / FeliCa)")
            d("Manufacturer", hex(f.manufacturer, " "))
            d("System code", hex(f.systemCode, " "))
        }
        NfcV.get(tag)?.let { v ->
            d("Standard", "ISO 15693 (NFC-V)")
            d("DSF ID", "0x%02X".format(v.dsfId.toInt() and 0xFF))
            d("Response flags", "0x%02X".format(v.responseFlags.toInt() and 0xFF))
        }
        IsoDep.get(tag)?.let { i ->
            d("ISO 14443-4", "Yes (smart card / DESFire style)")
            d("Historical bytes", hex(i.historicalBytes, " "))
            d("Hi-layer response", hex(i.hiLayerResponse, " "))
        }
        try {
            MifareClassic.get(tag)?.let { m ->
                val t = when (m.type) { MifareClassic.TYPE_CLASSIC -> "Classic"; MifareClassic.TYPE_PLUS -> "Plus"; MifareClassic.TYPE_PRO -> "Pro"; else -> "unknown" }
                if (chip == null) chip = Chip("MIFARE $t ${m.size / 1024}K", 0, 0)
                d("MIFARE sectors", m.sectorCount)
                d("MIFARE blocks", m.blockCount)
                d("MIFARE size", "${m.size} bytes")
                notes.put("MIFARE Classic data is protected by keys, so only the chip details are shown.")
            }
        } catch (e: Exception) { }
        if (!techs.contains("MifareClassic") && (sak == 0x08 || sak == 0x18 || sak == 0x09)) {
            if (chip == null) chip = Chip(if (sak == 0x18) "Probably MIFARE Classic 4K" else "Probably MIFARE Classic 1K", 0, 0)
            notes.put("This looks like MIFARE Classic, which this phone's NFC chip can't read inside. Only the ID is available.")
        }

        // Ultralight / NTAG family: identify and dump memory
        MifareUltralight.get(tag)?.let { u ->
            if (chip == null) chip = when (u.type) {
                MifareUltralight.TYPE_ULTRALIGHT -> Chip("MIFARE Ultralight", 16, 48)
                MifareUltralight.TYPE_ULTRALIGHT_C -> Chip("MIFARE Ultralight C", 48, 144)
                else -> Chip("Ultralight family", 16, 0)
            }
            val pages = chip!!.pages.takeIf { it > 0 } ?: 16
            val dump = JSONArray()
            try {
                u.connect()
                var p = 0
                while (p < pages) {
                    val block = u.readPages(p) // 4 pages = 16 bytes, wraps at the end
                    for (k in 0 until 4) {
                        if (p + k >= pages) break
                        dump.put(JSONObject().put("page", p + k).put("hex", hex(block.copyOfRange(k * 4, k * 4 + 4), " ")))
                    }
                    p += 4
                }
            } catch (e: Exception) {
                if (dump.length() > 0) notes.put("Some memory pages are password protected or could not be read, so the dump stops at page ${dump.length()}.")
            } finally { try { u.close() } catch (e: Exception) {} }
            if (dump.length() > 0) o.put("dump", dump)
        }

        chip?.let {
            o.put("chip", it.name)
            if (it.userBytes > 0) o.put("chipUserBytes", it.userBytes)
        }

        // NDEF content
        val ndef = Ndef.get(tag)
        if (ndef != null) {
            o.put("ndef", true)
            o.put("ndefType", when (ndef.type) {
                Ndef.NFC_FORUM_TYPE_1 -> "NFC Forum Type 1"
                Ndef.NFC_FORUM_TYPE_2 -> "NFC Forum Type 2"
                Ndef.NFC_FORUM_TYPE_3 -> "NFC Forum Type 3"
                Ndef.NFC_FORUM_TYPE_4 -> "NFC Forum Type 4"
                Ndef.MIFARE_CLASSIC -> "MIFARE Classic"
                else -> ndef.type.substringAfterLast('.')
            })
            o.put("maxSize", ndef.maxSize)
            o.put("writable", ndef.isWritable)
            o.put("canLock", ndef.canMakeReadOnly())
            val msg = ndef.cachedNdefMessage
            if (msg != null) {
                o.put("used", msg.byteArrayLength)
                o.put("raw", Base64.encodeToString(msg.toByteArray(), Base64.NO_WRAP))
                o.put("records", decodeMessage(msg))
            } else {
                o.put("used", 0)
                o.put("records", JSONArray())
            }
        } else {
            o.put("ndef", false)
            o.put("records", JSONArray())
            if (NdefFormatable.get(tag) != null) {
                o.put("formatable", true)
                notes.put("This tag is blank and not set up yet. Writing to it will set it up automatically.")
            } else {
                notes.put("This tag can't store NFC data (NDEF), so it can be read for its ID but not written.")
            }
        }
        o.put("details", details)
        o.put("notes", notes)
        o.put("ok", true)
        return o
    }

    private val URI_PREFIX = arrayOf(
        "", "http://www.", "https://www.", "http://", "https://", "tel:", "mailto:",
        "ftp://anonymous:anonymous@", "ftp://ftp.", "ftps://", "sftp://", "smb://", "nfs://", "ftp://",
        "dav://", "news:", "telnet://", "imap:", "rtsp://", "urn:", "pop:", "sip:", "sips:", "tftp:",
        "btspp://", "btl2cap://", "btgoep://", "tcpobex://", "irdaobex://", "file://", "urn:epc:id:",
        "urn:epc:tag:", "urn:epc:pat:", "urn:epc:raw:", "urn:epc:", "urn:nfc:"
    )

    fun decodeMessage(msg: NdefMessage): JSONArray {
        val arr = JSONArray()
        for (r in msg.records) arr.put(decodeRecord(r))
        return arr
    }

    private fun tnfName(t: Short) = when (t) {
        NdefRecord.TNF_EMPTY -> "Empty"
        NdefRecord.TNF_WELL_KNOWN -> "Well known"
        NdefRecord.TNF_MIME_MEDIA -> "MIME"
        NdefRecord.TNF_ABSOLUTE_URI -> "Absolute URI"
        NdefRecord.TNF_EXTERNAL_TYPE -> "External"
        NdefRecord.TNF_UNKNOWN -> "Unknown"
        NdefRecord.TNF_UNCHANGED -> "Unchanged"
        else -> "Reserved"
    }

    private fun decodeRecord(r: NdefRecord): JSONObject {
        val o = JSONObject()
        val type = String(r.type ?: ByteArray(0), Charsets.US_ASCII)
        val p = r.payload ?: ByteArray(0)
        o.put("tnf", tnfName(r.tnf)).put("type", type).put("bytes", p.size).put("payloadHex", hex(p, " "))
        try {
            when {
                r.tnf == NdefRecord.TNF_WELL_KNOWN && r.type.contentEquals(NdefRecord.RTD_URI) && p.isNotEmpty() -> {
                    val idx = p[0].toInt() and 0xFF
                    val prefix = if (idx < URI_PREFIX.size) URI_PREFIX[idx] else ""
                    o.put("kind", "uri").put("value", prefix + String(p, 1, p.size - 1, Charsets.UTF_8))
                }
                r.tnf == NdefRecord.TNF_ABSOLUTE_URI -> o.put("kind", "uri").put("value", type)
                r.tnf == NdefRecord.TNF_WELL_KNOWN && r.type.contentEquals(NdefRecord.RTD_TEXT) && p.isNotEmpty() -> {
                    val status = p[0].toInt() and 0xFF
                    val utf16 = (status and 0x80) != 0
                    val langLen = status and 0x3F
                    val lang = String(p, 1, langLen, Charsets.US_ASCII)
                    val text = String(p, 1 + langLen, p.size - 1 - langLen, if (utf16) Charset.forName("UTF-16") else Charsets.UTF_8)
                    o.put("kind", "text").put("value", text).put("lang", lang)
                }
                r.tnf == NdefRecord.TNF_WELL_KNOWN && r.type.contentEquals(NdefRecord.RTD_SMART_POSTER) -> {
                    o.put("kind", "smartposter").put("children", decodeMessage(NdefMessage(p)))
                }
                r.tnf == NdefRecord.TNF_MIME_MEDIA -> {
                    val mime = type.lowercase()
                    when {
                        mime == "application/vnd.wfa.wsc" -> o.put("kind", "wifi").put("wifi", parseWifi(p))
                        mime == "text/vcard" || mime == "text/x-vcard" -> o.put("kind", "contact").put("value", String(p, Charsets.UTF_8))
                        mime.startsWith("text/") || mime.endsWith("json") || mime.endsWith("xml") ->
                            o.put("kind", "mimetext").put("mime", type).put("value", String(p, Charsets.UTF_8))
                        else -> o.put("kind", "mime").put("mime", type)
                    }
                }
                r.tnf == NdefRecord.TNF_EXTERNAL_TYPE && type == "android.com:pkg" ->
                    o.put("kind", "app").put("value", String(p, Charsets.US_ASCII))
                r.tnf == NdefRecord.TNF_EXTERNAL_TYPE -> o.put("kind", "external").put("value", String(p, Charsets.UTF_8))
                r.tnf == NdefRecord.TNF_EMPTY -> o.put("kind", "empty")
                else -> o.put("kind", "other")
            }
        } catch (e: Exception) {
            o.put("kind", "other").put("error", friendlyError(e))
        }
        return o
    }

    private fun parseWifi(p: ByteArray): JSONObject {
        val w = JSONObject()
        fun walk(b: ByteArray) {
            var i = 0
            while (i + 4 <= b.size) {
                val t = u16(b, i); val len = u16(b, i + 2)
                if (i + 4 + len > b.size) break
                val v = b.copyOfRange(i + 4, i + 4 + len)
                when (t) {
                    0x100E -> walk(v)
                    0x1045 -> w.put("ssid", String(v, Charsets.UTF_8))
                    0x1027 -> w.put("password", String(v, Charsets.UTF_8))
                    0x1003 -> if (v.size >= 2) w.put("auth", when (u16(v, 0)) {
                        0x0001 -> "Open"; 0x0002 -> "WPA"; 0x0010 -> "WPA2"; 0x0020 -> "WPA2"; 0x0022 -> "WPA/WPA2"; else -> "0x%04X".format(u16(v, 0))
                    })
                    0x100F -> if (v.size >= 2) w.put("encryption", when (u16(v, 0)) {
                        0x0001 -> "None"; 0x0004 -> "TKIP"; 0x0008 -> "AES"; 0x000C -> "AES/TKIP"; else -> "0x%04X".format(u16(v, 0))
                    })
                }
                i += 4 + len
            }
        }
        walk(p)
        return w
    }

    // ---------- building ----------
    private fun tlv(t: Int, v: ByteArray): ByteArray =
        byteArrayOf((t shr 8).toByte(), t.toByte(), (v.size shr 8).toByte(), v.size.toByte()) + v

    private fun short(n: Int) = byteArrayOf((n shr 8).toByte(), n.toByte())

    private fun wifiRecord(ssid: String, password: String, security: String): NdefRecord {
        if (ssid.isBlank()) throw IllegalArgumentException("Wi-Fi needs a network name")
        val open = security == "open"
        if (!open && password.length < 8) throw IllegalArgumentException("Wi-Fi password must be at least 8 characters")
        val cred = tlv(0x1026, byteArrayOf(1)) +
            tlv(0x1045, ssid.toByteArray(Charsets.UTF_8)) +
            tlv(0x1003, short(if (open) 0x0001 else 0x0020)) +
            tlv(0x100F, short(if (open) 0x0001 else 0x0008)) +
            tlv(0x1027, (if (open) "" else password).toByteArray(Charsets.UTF_8)) +
            tlv(0x1020, ByteArray(6) { 0xFF.toByte() })
        val payload = tlv(0x104A, byteArrayOf(0x10)) + tlv(0x100E, cred)
        return NdefRecord.createMime("application/vnd.wfa.wsc", payload)
    }

    private fun vcardEsc(s: String) = s.replace("\\", "\\\\").replace(",", "\\,").replace(";", "\\;").replace("\n", "\\n")

    private fun buildRecord(j: JSONObject): NdefRecord {
        fun s(k: String) = j.optString(k, "").trim()
        return when (j.optString("kind")) {
            "url" -> {
                var u = s("url")
                if (u.isEmpty()) throw IllegalArgumentException("Link is empty")
                if (!u.contains("://")) u = "https://$u"
                NdefRecord.createUri(u)
            }
            "text" -> {
                if (s("text").isEmpty()) throw IllegalArgumentException("Text is empty")
                NdefRecord.createTextRecord("en", j.optString("text"))
            }
            "phone" -> {
                val n = s("number").replace(" ", "")
                if (n.isEmpty()) throw IllegalArgumentException("Phone number is empty")
                NdefRecord.createUri("tel:$n")
            }
            "sms" -> {
                val n = s("number").replace(" ", "")
                if (n.isEmpty()) throw IllegalArgumentException("Text message needs a number")
                val body = s("body")
                NdefRecord.createUri("sms:$n" + if (body.isNotEmpty()) "?body=" + Uri.encode(body) else "")
            }
            "email" -> {
                val to = s("to")
                if (!to.contains("@")) throw IllegalArgumentException("Email address doesn't look right")
                val q = mutableListOf<String>()
                if (s("subject").isNotEmpty()) q.add("subject=" + Uri.encode(s("subject")))
                if (s("body").isNotEmpty()) q.add("body=" + Uri.encode(s("body")))
                NdefRecord.createUri("mailto:$to" + if (q.isNotEmpty()) "?" + q.joinToString("&") else "")
            }
            "wifi" -> wifiRecord(s("ssid"), j.optString("password", ""), j.optString("security", "wpa2"))
            "contact" -> {
                val name = s("name")
                if (name.isEmpty()) throw IllegalArgumentException("Contact needs a name")
                val sb = StringBuilder("BEGIN:VCARD\r\nVERSION:3.0\r\n")
                sb.append("FN:").append(vcardEsc(name)).append("\r\n")
                sb.append("N:;").append(vcardEsc(name)).append(";;;\r\n")
                if (s("org").isNotEmpty()) sb.append("ORG:").append(vcardEsc(s("org"))).append("\r\n")
                if (s("tel").isNotEmpty()) sb.append("TEL;TYPE=CELL:").append(s("tel")).append("\r\n")
                if (s("email").isNotEmpty()) sb.append("EMAIL:").append(s("email")).append("\r\n")
                if (s("web").isNotEmpty()) sb.append("URL:").append(s("web")).append("\r\n")
                sb.append("END:VCARD\r\n")
                NdefRecord.createMime("text/vcard", sb.toString().toByteArray(Charsets.UTF_8))
            }
            "geo" -> {
                val q = s("place")
                if (q.isEmpty()) throw IllegalArgumentException("Location is empty")
                val isCoords = Regex("^-?\\d+(\\.\\d+)?\\s*,\\s*-?\\d+(\\.\\d+)?$").matches(q)
                NdefRecord.createUri(if (isCoords) "geo:" + q.replace(" ", "") else "geo:0,0?q=" + Uri.encode(q))
            }
            "app" -> {
                val pkg = s("package")
                if (!Regex("^[A-Za-z][\\w]*(\\.[A-Za-z][\\w]*)+$").matches(pkg)) throw IllegalArgumentException("App package name doesn't look right (e.g. com.whatsapp)")
                NdefRecord.createApplicationRecord(pkg)
            }
            else -> throw IllegalArgumentException("Unknown record type")
        }
    }

    /** job: {records:[...]} or {raw: base64 NDEF message} */
    fun buildMessage(job: JSONObject): NdefMessage {
        if (job.has("raw")) return NdefMessage(Base64.decode(job.getString("raw"), Base64.DEFAULT))
        val list = job.optJSONArray("records") ?: JSONArray()
        if (list.length() == 0) throw IllegalArgumentException("Add at least one record first")
        val recs = Array(list.length()) { buildRecord(list.getJSONObject(it)) }
        return NdefMessage(recs)
    }

    fun measure(job: JSONObject): JSONObject = try {
        val m = buildMessage(job)
        JSONObject().put("ok", true).put("bytes", m.byteArrayLength)
    } catch (e: Exception) {
        JSONObject().put("ok", false).put("error", friendlyError(e))
    }

    // ---------- writing ----------
    private fun fail(action: String, msg: String) = JSONObject().put("ok", false).put("action", action).put("error", msg)

    fun write(tag: Tag, msg: NdefMessage, lock: Boolean, action: String = "write"): JSONObject {
        val uid = hex(tag.id, ":")
        val size = msg.byteArrayLength
        try {
            val ndef = Ndef.get(tag)
            if (ndef != null) {
                ndef.connect()
                try {
                    if (!ndef.isWritable) return fail(action, "This tag is locked (read-only), so it can't be changed.").put("uid", uid)
                    if (size > ndef.maxSize) return fail(action, "Too big for this tag: it needs $size bytes and the tag holds ${ndef.maxSize}.").put("uid", uid)
                    ndef.writeNdefMessage(msg)
                    val verified = try {
                        ndef.ndefMessage?.toByteArray()?.contentEquals(msg.toByteArray()) == true
                    } catch (e: Exception) { false }
                    val out = JSONObject().put("ok", true).put("action", action).put("uid", uid)
                        .put("bytes", size).put("maxSize", ndef.maxSize).put("verified", verified)
                    if (lock) {
                        if (ndef.canMakeReadOnly()) out.put("locked", ndef.makeReadOnly())
                        else out.put("locked", false).put("lockNote", "This tag type can't be locked from a phone.")
                    }
                    return out
                } finally { try { ndef.close() } catch (e: Exception) {} }
            }
            val f = NdefFormatable.get(tag)
            if (f != null) {
                f.connect()
                try {
                    if (lock) f.formatReadOnly(msg) else f.format(msg)
                } finally { try { f.close() } catch (e: Exception) {} }
                return JSONObject().put("ok", true).put("action", action).put("uid", uid).put("bytes", size)
                    .put("verified", false).put("formatted", true).put("locked", lock)
            }
            return fail(action, "This tag can't store NFC data (NDEF), so it can't be written.").put("uid", uid)
        } catch (e: Exception) {
            return fail(action, friendlyError(e)).put("uid", uid)
        }
    }

    fun erase(tag: Tag): JSONObject =
        write(tag, NdefMessage(NdefRecord(NdefRecord.TNF_EMPTY, null, null, null)), false, "erase")

    fun lock(tag: Tag): JSONObject {
        val uid = hex(tag.id, ":")
        val ndef = Ndef.get(tag) ?: return fail("lock", "This tag isn't set up for NFC data yet. Write something to it first.").put("uid", uid)
        return try {
            ndef.connect()
            try {
                when {
                    !ndef.isWritable -> fail("lock", "This tag is already locked.").put("uid", uid)
                    !ndef.canMakeReadOnly() -> fail("lock", "This tag type can't be locked from a phone.").put("uid", uid)
                    ndef.makeReadOnly() -> JSONObject().put("ok", true).put("action", "lock").put("uid", uid).put("locked", true)
                    else -> fail("lock", "The tag refused to lock.").put("uid", uid)
                }
            } finally { try { ndef.close() } catch (e: Exception) {} }
        } catch (e: Exception) { fail("lock", friendlyError(e)).put("uid", uid) }
    }
}
