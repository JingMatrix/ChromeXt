package org.matrix.chromext.script

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import org.matrix.chromext.Chrome
import org.matrix.chromext.utils.Log
import org.matrix.chromext.utils.invokeMethod
import org.matrix.chromext.utils.isChromeXtFrontEnd
import org.matrix.chromext.utils.isDevToolsFrontEnd
import org.matrix.chromext.utils.isUserScript
import org.matrix.chromext.utils.matching
import org.matrix.chromext.utils.parseOrigin
import org.matrix.chromext.utils.resolveContentUrl
import org.matrix.chromext.utils.shouldBypassSandbox

object ScriptDbManager {

  // Characters per substr() chunk when reading `code` / `storage`; far below
  // any CursorWindow limit even for multi-byte text.
  private const val TEXT_CHUNK_SIZE = 256 * 1024

  // An exception escaping this initializer surfaces as
  // ExceptionInInitializerError, after which every access to this object
  // throws NoClassDefFoundError and the whole module is dead. Degrade to an
  // empty script list instead.
  val scripts: MutableList<Script> =
      runCatching { query() }
          .getOrElse {
            Log.ex(it, "Fail to load scripts from SQL database.")
            mutableListOf()
          }
  val cosmeticFilters: MutableMap<String, String>
  val userAgents: MutableMap<String, String>
  val cspRules: MutableMap<String, String>
  var keepStorage: Boolean

  init {
    val ctx = Chrome.getContext()
    @Suppress("UNCHECKED_CAST")
    cosmeticFilters =
        ctx.getSharedPreferences("CosmeticFilter", Context.MODE_PRIVATE).getAll()
            as MutableMap<String, String>
    @Suppress("UNCHECKED_CAST")
    userAgents =
        ctx.getSharedPreferences("UserAgent", Context.MODE_PRIVATE).getAll()
            as MutableMap<String, String>
    @Suppress("UNCHECKED_CAST")
    cspRules =
        ctx.getSharedPreferences("CSPRule", Context.MODE_PRIVATE).getAll()
            as MutableMap<String, String>

    keepStorage =
        ctx.getSharedPreferences("ChromeXt", Context.MODE_PRIVATE).getBoolean("keep_storage", true)
  }

  fun insert(vararg script: Script) {
    val dbHelper = ScriptDbHelper(Chrome.getContext())
    val db = dbHelper.writableDatabase
    script.forEach {
      val lines = db.delete("script", "id = ?", arrayOf(it.id))
      if (lines > 0) {
        val id = it.id
        Log.d("Update ${lines} rows with id ${id}")
        if (keepStorage) it.storage = scripts.find { it.id == id }?.storage
      }
      val values =
          ContentValues().apply {
            put("id", it.id)
            put("code", it.code)
            put("meta", it.meta)
            if (it.storage != null) {
              put("storage", it.storage.toString())
            }
          }
      runCatching { db.insertOrThrow("script", null, values) }
          .onFailure {
            Log.e("Fail to store script ${values.getAsString("id")} into SQL database.")
            Log.ex(it)
          }
    }
    dbHelper.close()
  }

  private fun fixEncoding(url: String, path: String, codes: MutableList<String>) {
    if (path.endsWith(".js") || path.endsWith(".txt")) {
      // Fix encoding for local text files
      val inputStream = Chrome.getContext().contentResolver.openInputStream(Uri.parse(url))
      val text = inputStream?.bufferedReader()?.readText()
      if (text != null) {
        val data = JSONObject(mapOf("utf-8" to text))
        codes.add("window.content=${data};")
        codes.add(Local.encoding)
      }
      inputStream?.close()
    } else if (url.endsWith(".js") || url.endsWith(".txt")) {
      // Fix encoding for remote text files
      codes.add(Local.encoding)
    }

    if (codes.size > 1 && (url.endsWith(".txt") || path.endsWith(".txt")))
        codes.add("fixEncoding();")
  }

  fun invokeScript(url: String, webView: Any? = null, frameId: String? = null) {
    val codes = mutableListOf<String>(Local.initChromeXt)
    val path = resolveContentUrl(url)
    val webSettings = webView?.invokeMethod { name == "getSettings" }

    var trustedPage = true
    // Whether ChromeXt is accessible in the global context
    var runScripts = false
    // Whether UserScripts are invoked
    var bypassSandbox = false

    fixEncoding(url, path, codes)

    if (isUserScript(url, path)) {
      trustedPage = false
      codes.add(Local.promptInstallUserScript)
      bypassSandbox = shouldBypassSandbox(url)
    } else if (isDevToolsFrontEnd(url)) {
      codes.add(Local.customizeDevTool)
      webSettings?.invokeMethod(null) { name == "setUserAgentString" }
    } else if (!isChromeXtFrontEnd(url)) {
      val origin = parseOrigin(url)
      if (origin != null) {
        if (cspRules.contains(origin)) {
          runCatching {
            val rule = JSONArray(cspRules.get(origin))
            codes.add("Symbol.ChromeXt.cspRules.push(...${rule});${Local.cspRule}")
          }
        }
        if (cosmeticFilters.contains(origin)) {
          runCatching {
            val filter = JSONArray(cosmeticFilters.get(origin))
            codes.add("Symbol.ChromeXt.filters.push(...${filter});${Local.cosmeticFilter}")
          }
        }
        if (userAgents.contains(origin)) {
          val agent = userAgents.get(origin)
          codes.add("Object.defineProperties(window.navigator,{userAgent:{value:'${agent}'}});")
          webSettings?.invokeMethod(agent) { name == "setUserAgentString" }
        }
        trustedPage = false
        runScripts = true
      }
    }

    if (trustedPage) {
      codes.add("globalThis.ChromeXt = Symbol.ChromeXt;")
    } else if (runScripts) {
      codes.add("Symbol.ChromeXt.lock(${Local.key}, '${Local.name}');")
    }
    codes.add("//# sourceURL=local://ChromeXt/init" + if (frameId == null) "" else "/" + frameId)
    webSettings?.invokeMethod(true) { name == "setJavaScriptEnabled" }
    val initScript = codes.joinToString("\n")

    val asyncEvaluation = bypassSandbox || frameId != null
    var framesGranted = false

    if (!asyncEvaluation)
        Chrome.evaluateJavascript(
            listOf(initScript),
            webView,
            frameId,
            bypassSandbox,
            bypassSandbox,
        )
    codes.clear()
    if (asyncEvaluation) codes.add(initScript)
    if (runScripts) {
      scripts
          .filter { matching(it, url) && !(frameId != null && it.noframes) }
          .forEach {
            if (it.grant.contains("frames")) framesGranted = true
            GM.bootstrap(it, codes)
          }
      if (!asyncEvaluation) Chrome.evaluateJavascript(codes, webView, frameId)
    }
    if (asyncEvaluation)
        Chrome.evaluateJavascript(codes, webView, frameId, bypassSandbox, bypassSandbox)

    if (framesGranted && frameId == null) Chrome.injectFrames(webView)
  }

  fun updateScriptStorage() {
    val dbHelper = ScriptDbHelper(Chrome.getContext())
    val db = dbHelper.writableDatabase
    scripts.forEach {
      if (it.storage != null) {
        val values = ContentValues().apply { put("storage", it.storage.toString()) }
        if (db.update("script", values, "id = ?", arrayOf(it.id)).toString() == "-1") {
          Log.e("Updating scriptStorage failed for: " + it.id)
        } else {
          Log.d("ScriptStorage updated for " + it.id)
        }
      }
    }
    dbHelper.close()
  }

  private fun query(
      selection: String? = null,
      selectionArgs: Array<String>? = null,
  ): MutableList<Script> {
    val dbHelper = ScriptDbHelper(Chrome.getContext())
    try {
      val db = dbHelper.readableDatabase
      // Only the small columns go through the bulk cursor. `code` and
      // `storage` can each exceed the CursorWindow (a script caching data
      // in GM storage easily passes 10MB), and a single such row makes
      // moveToNext() throw SQLiteBlobTooBigException for the whole query.
      // They are read per script below, in chunks, with failures isolated
      // to that script.
      val rows = mutableListOf<Pair<String, String>>()
      db.query("script", arrayOf("id", "meta"), selection, selectionArgs, null, null, null)
          .use { cursor ->
            while (cursor.moveToNext()) {
              rows.add(
                  cursor.getString(cursor.getColumnIndexOrThrow("id")) to
                      cursor.getString(cursor.getColumnIndexOrThrow("meta")))
            }
          }
      val queriedScripts = mutableListOf<Script>()
      rows.forEach { (id, meta) ->
        runCatching {
              val code = readTextColumn(db, "code", id)
              val storage = readTextColumn(db, "storage", id)
              if (code != null) {
                val script = parseScript(meta + code, storage)
                if (script != null && script.id == id) {
                  queriedScripts.add(script)
                }
              }
            }
            .onFailure {
              // Skip only this script. Leaving its row untouched also keeps
              // updateScriptStorage() from overwriting storage that failed
              // to load with an empty object.
              Log.e("Fail to load script ${id} from SQL database, skipping it.")
              Log.ex(it)
            }
      }
      return queriedScripts
    } finally {
      dbHelper.close()
    }
  }

  /**
   * Reads one TEXT column of one script row in chunks, so a value larger than the CursorWindow
   * can still be loaded. Returns null when the row or the value is NULL. [column] must be a
   * fixed internal column name, never user input.
   */
  private fun readTextColumn(db: SQLiteDatabase, column: String, id: String): String? {
    val length =
        db.rawQuery("SELECT length(${column}) FROM script WHERE id = ?", arrayOf(id)).use {
            cursor ->
          if (!cursor.moveToFirst() || cursor.isNull(0)) return null
          cursor.getInt(0)
        }
    if (length == 0) return ""
    val builder = StringBuilder(length)
    // substr() positions are 1-based and count characters for TEXT, matching
    // length() above.
    var offset = 1
    while (offset <= length) {
      val chunk =
          db.rawQuery(
                  "SELECT substr(${column}, ${offset}, ${TEXT_CHUNK_SIZE})" +
                      " FROM script WHERE id = ?",
                  arrayOf(id),
              )
              .use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
      if (chunk.isNullOrEmpty()) break
      builder.append(chunk)
      // Advance by code points, not UTF-16 units: SQLite counts characters,
      // so chunk.length would skip text after any surrogate pair.
      offset += chunk.codePointCount(0, chunk.length)
    }
    return builder.toString()
  }
}
