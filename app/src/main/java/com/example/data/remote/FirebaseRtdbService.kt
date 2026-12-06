package com.example.data.remote

import com.example.data.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class FirebaseRtdbService {

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private val baseUrl = "https://kushtia-depot-default-rtdb.firebaseio.com/MonicoOne"
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private fun executeGetBody(url: String): Pair<Boolean, String?> {
        return try {
            val req = Request.Builder().url(url).get().build()
            client.newCall(req).execute().use { res ->
                if (!res.isSuccessful) {
                    false to null
                } else {
                    true to res.body?.string()
                }
            }
        } catch (t: Throwable) {
            t.printStackTrace()
            false to null
        }
    }

    suspend fun fetchSyncMetaTimestamp(): Long? = withContext(Dispatchers.IO) {
        try {
            val (ok, body) = executeGetBody("$baseUrl/sync_meta/lastUpdated.json")
            if (!ok) null else body?.trim()?.toLongOrNull()
        } catch (_: Throwable) {
            null
        }
    }

    suspend fun fetchMenusShallowKeys(): Set<String> = withContext(Dispatchers.IO) {
        val set = mutableSetOf<String>()
        try {
            val (ok, body) = executeGetBody("$baseUrl/menus.json?shallow=true")
            if (!ok || body.isNullOrBlank()) return@withContext set
            val trimmed = body.trim()
            if (trimmed.startsWith("{")) {
                val json = JSONObject(trimmed)
                val keys = json.keys()
                while (keys.hasNext()) {
                    set.add(keys.next())
                }
            }
        } catch (t: Throwable) {
            t.printStackTrace()
        }
        set
    }

    suspend fun notifySyncMeta(changeType: String = "general"): Boolean = withContext(Dispatchers.IO) {
        try {
            val json = JSONObject()
                .put("lastUpdated", System.currentTimeMillis())
                .put("changeType", changeType)
                .put("source", "android_app")
                .toString()
            val req = Request.Builder()
                .url("$baseUrl/sync_meta.json")
                .put(json.toRequestBody(jsonMedia))
                .build()
            client.newCall(req).execute().use { it.isSuccessful }
        } catch (_: Throwable) {
            false
        }
    }

    fun fetchStringProperty(url: String): String? {
        return try {
            val (ok, rawBody) = executeGetBody(url)
            if (!ok) return null
            val body = rawBody?.trim()
            if (body == null || body == "null" || body.isBlank()) null
            else if (body.startsWith("\"") && body.endsWith("\"") && body.length >= 2) {
                body.substring(1, body.length - 1).replace("\\\"", "\"").replace("\\\\", "\\")
            } else {
                body
            }
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Ultra-fast single user authentication and profile fetch (<300ms, only ~150 bytes).
     * Bypasses full payload download by directly querying node properties in RTDB.
     */
    suspend fun fetchSingleUser(userId: String): User? = withContext(Dispatchers.IO) {
        val clean = userId.trim()
        if (clean.isBlank()) return@withContext null

        var matchedKey: String? = null
        val candidates = listOf(clean.uppercase(), clean, clean.lowercase()).distinct()
        for (c in candidates) {
            val testPass = fetchStringProperty("$baseUrl/users/$c/password.json")
            if (testPass != null) {
                matchedKey = c
                break
            }
        }

        if (matchedKey == null) {
            try {
                val (ok, shallowBody) = executeGetBody("$baseUrl/users.json?shallow=true")
                if (ok && !shallowBody.isNullOrBlank() && shallowBody != "null" && shallowBody.trim().startsWith("{")) {
                    val sJson = JSONObject(shallowBody.trim())
                    val keys = sJson.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        if (k.equals(clean, ignoreCase = true)) {
                            matchedKey = k
                            break
                        }
                    }
                }
            } catch (t: Throwable) {
                t.printStackTrace()
            }
        }

        if (matchedKey == null) return@withContext null

        try {
            coroutineScope {
                val passDeferred = async { fetchStringProperty("$baseUrl/users/$matchedKey/password.json") ?: "" }
                val nameDeferred = async { fetchStringProperty("$baseUrl/users/$matchedKey/fullName.json") ?: matchedKey }
                val roleDeferred = async { fetchStringProperty("$baseUrl/users/$matchedKey/role.json") ?: "MPO" }
                val statusDeferred = async { fetchStringProperty("$baseUrl/users/$matchedKey/status.json") ?: "active" }
                val empIdDeferred = async { fetchStringProperty("$baseUrl/users/$matchedKey/employeeId.json") ?: matchedKey }

                val pass = passDeferred.await()
                val name = nameDeferred.await()
                val role = roleDeferred.await()
                val status = statusDeferred.await()
                val empId = empIdDeferred.await().ifBlank { matchedKey }

                User(
                    employeeId = empId,
                    fullName = name,
                    password = pass,
                    role = role,
                    status = status,
                    profilePic = ""
                )
            }
        } catch (t: Throwable) {
            t.printStackTrace()
            null
        }
    }

    suspend fun fetchUserProfilePic(userId: String): String? = withContext(Dispatchers.IO) {
        val clean = userId.trim()
        if (clean.isBlank()) return@withContext null
        fetchStringProperty("$baseUrl/users/$clean/profilePic.json")
    }

    suspend fun fetchUsersOrNull(): Map<String, User>? = withContext(Dispatchers.IO) {
        val (ok, body) = executeGetBody("$baseUrl/users.json")
        if (!ok) return@withContext null
        val result = mutableMapOf<String, User>()
        try {
            val trimmed = body?.trim()
            if (trimmed.isNullOrBlank() || trimmed == "null" || trimmed == "{}") return@withContext result

            val json = JSONObject(trimmed)
            val keys = json.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val uObj = json.optJSONObject(key) ?: continue
                val empId = uObj.optString("employeeId", key).ifBlank { key }.uppercase()
                result[key.uppercase()] = User(
                    employeeId = empId,
                    fullName = uObj.optString("fullName", key),
                    password = uObj.optString("password", ""),
                    role = uObj.optString("role", "MPO").ifBlank { "MPO" },
                    status = uObj.optString("status", "active").ifBlank { "active" },
                    profilePic = uObj.optString("profilePic", "")
                )
            }
            result
        } catch (t: Throwable) {
            t.printStackTrace()
            null
        }
    }

    suspend fun fetchUsers(): Map<String, User> = fetchUsersOrNull() ?: emptyMap()

    private fun normalizeMenuGroup(raw: String): String {
        val clean = raw.trim().lowercase()
        return when (clean) {
            "", "null" -> "grid2"
            "grid1", "grid-1", "grid_1" -> "grid1"
            "grid2", "grid-2", "grid_2" -> "grid2"
            "grid3", "grid-3", "grid_3" -> "grid3"
            "grid4", "grid-4", "grid_4" -> "grid4"
            "grid5", "grid-5", "grid_5" -> "grid5"
            "grid_stock", "grid-stock", "stock" -> "grid_stock"
            "grid6", "grid-6", "grid_6" -> "grid6"
            else -> raw.trim()
        }
    }

    suspend fun fetchMenusOrNull(): List<MenuItem>? = withContext(Dispatchers.IO) {
        val (ok, body) = executeGetBody("$baseUrl/menus.json")
        if (!ok) return@withContext null
        val list = mutableListOf<MenuItem>()
        try {
            val trimmed = body?.trim()
            if (trimmed.isNullOrBlank() || trimmed == "null" || trimmed == "{}" || trimmed == "[]") {
                return@withContext list
            }

            val rawItems = mutableListOf<Pair<String, JSONObject>>()
            if (trimmed.startsWith("[")) {
                val arr = JSONArray(trimmed)
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i)
                    if (obj != null) {
                        val itemId = obj.optString("id").ifBlank { "-M$i" }
                        rawItems.add(itemId to obj)
                    }
                }
            } else {
                val json = JSONObject(trimmed)
                val keys = json.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val obj = json.optJSONObject(key) ?: continue
                    rawItems.add(key to obj)
                }
            }

            for ((key, obj) in rawItems) {
                val imgList = mutableListOf<String>()
                val imgArr = obj.optJSONArray("images")
                if (imgArr != null) {
                    for (i in 0 until imgArr.length()) {
                        val s = imgArr.optString(i)
                        if (!s.isNullOrBlank() && s != "null") imgList.add(s.trim())
                    }
                } else {
                    val imgObj = obj.optJSONObject("images")
                    if (imgObj != null) {
                        val sKeys = imgObj.keys().asSequence().toList().sortedWith(Comparator { a, b ->
                            val aNum = a.toIntOrNull()
                            val bNum = b.toIntOrNull()
                            if (aNum != null && bNum != null) aNum.compareTo(bNum) else a.compareTo(b)
                        })
                        for (k in sKeys) {
                            val s = imgObj.optString(k)
                            if (!s.isNullOrBlank() && s != "null") imgList.add(s.trim())
                        }
                    } else {
                        val singleImg = obj.optString("images", "")
                        if (singleImg.isNotBlank() && singleImg != "null") {
                            if (singleImg.contains(",") && !singleImg.startsWith("data:") && !singleImg.contains(";base64,")) {
                                singleImg.split(",").map { it.trim() }.filter { it.isNotBlank() }.forEach { imgList.add(it) }
                            } else {
                                imgList.add(singleImg.trim())
                            }
                        }
                    }
                }

                val fallbackImg = listOf(
                    obj.optString("image"),
                    obj.optString("imageUrl"),
                    obj.optString("image_url"),
                    obj.optString("photo"),
                    obj.optString("picture")
                ).firstOrNull { !it.isNullOrBlank() && it != "null" }
                if (!fallbackImg.isNullOrBlank() && !imgList.contains(fallbackImg.trim())) {
                    imgList.add(fallbackImg.trim())
                }

                val extractedUrl = listOf(
                    obj.optString("url"),
                    obj.optString("fileUrl"),
                    obj.optString("file_url"),
                    obj.optString("fileURL"),
                    obj.optString("pdfUrl"),
                    obj.optString("pdf_url"),
                    obj.optString("pdfURL"),
                    obj.optString("pdf"),
                    obj.optString("file"),
                    obj.optString("downloadUrl"),
                    obj.optString("download_url"),
                    obj.optString("link"),
                    obj.optString("targetUrl"),
                    obj.optString("docUrl"),
                    obj.optString("attachment"),
                    obj.optString("filePath")
                ).firstOrNull { !it.isNullOrBlank() && it != "null" }?.trim() ?: ""

                val itemTitle = obj.optString("title", "").trim()
                if (itemTitle.isBlank() && extractedUrl.isBlank() && imgList.isEmpty()) {
                    continue // Skip empty/ghost records in Firebase
                }

                val seenMap = mutableMapOf<String, Boolean>()
                val seenObj = obj.optJSONObject("seenBy")
                if (seenObj != null) {
                    val sKeys = seenObj.keys()
                    while (sKeys.hasNext()) {
                        val sk = sKeys.next()
                        seenMap[sk] = seenObj.optBoolean(sk, true)
                    }
                }

                val groupVal = normalizeMenuGroup(obj.optString("group", "grid2"))

                list.add(
                    MenuItem(
                        id = key,
                        group = groupVal,
                        title = itemTitle.ifBlank { "Untitled" },
                        icon = obj.optString("icon", "fa-folder").ifBlank { "fa-folder" },
                        url = extractedUrl,
                        images = imgList,
                        allowedRole = obj.optString("allowedRole", "ALL").ifBlank { "ALL" },
                        month = obj.optString("month", "").let { if (it == "null") "" else it },
                        date = obj.optString("date", "").let { if (it == "null") "" else it },
                        color = obj.optString("color", "").let { if (it == "null") "" else it },
                        isPinned = obj.optBoolean("isPinned", false),
                        status = obj.optString("status", "active").ifBlank { "active" },
                        seenBy = seenMap
                    )
                )
            }
            list
        } catch (t: Throwable) {
            t.printStackTrace()
            null
        }
    }

    suspend fun fetchMenus(): List<MenuItem> = fetchMenusOrNull() ?: emptyList()

    suspend fun fetchSlidersOrNull(): List<SliderItem>? = withContext(Dispatchers.IO) {
        val (ok, body) = executeGetBody("$baseUrl/sliders.json")
        if (!ok) return@withContext null
        val list = mutableListOf<SliderItem>()
        try {
            val trimmed = body?.trim()
            if (trimmed.isNullOrBlank() || trimmed == "null" || trimmed == "{}" || trimmed == "[]") {
                return@withContext list
            }
            val json = JSONObject(trimmed)
            val keys = json.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val obj = json.optJSONObject(key) ?: continue
                val title = obj.optString("title", "").trim()
                val image = obj.optString("image", "").trim()
                if (title.isBlank() && image.isBlank()) continue
                list.add(SliderItem(id = key, title = title, image = image))
            }
            list
        } catch (t: Throwable) {
            t.printStackTrace()
            null
        }
    }

    suspend fun fetchSliders(): List<SliderItem> = fetchSlidersOrNull() ?: emptyList()

    suspend fun fetchNoticesOrNull(): List<NoticeItem>? = withContext(Dispatchers.IO) {
        val (ok, body) = executeGetBody("$baseUrl/notices.json")
        if (!ok) return@withContext null
        val list = mutableListOf<NoticeItem>()
        try {
            val trimmed = body?.trim()
            if (trimmed.isNullOrBlank() || trimmed == "null" || trimmed == "{}" || trimmed == "[]") {
                return@withContext list
            }
            val json = JSONObject(trimmed)
            val keys = json.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val obj = json.optJSONObject(key) ?: continue
                val text = obj.optString("text", "").trim()
                if (text.isBlank()) continue
                list.add(NoticeItem(id = key, text = text))
            }
            list
        } catch (t: Throwable) {
            t.printStackTrace()
            null
        }
    }

    suspend fun fetchNotices(): List<NoticeItem> = fetchNoticesOrNull() ?: emptyList()

    suspend fun fetchPopupsOrNull(): List<PopupNotice>? = withContext(Dispatchers.IO) {
        val (ok, body) = executeGetBody("$baseUrl/popup_notices.json")
        if (!ok) return@withContext null
        val list = mutableListOf<PopupNotice>()
        try {
            val trimmed = body?.trim()
            if (trimmed.isNullOrBlank() || trimmed == "null" || trimmed == "{}" || trimmed == "[]") {
                return@withContext list
            }
            val json = JSONObject(trimmed)
            val keys = json.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val obj = json.optJSONObject(key) ?: continue
                val title = obj.optString("title", "").trim()
                val pBody = obj.optString("body", "").trim()
                val image = obj.optString("image", "").trim()
                if (title.isBlank() && pBody.isBlank() && image.isBlank()) continue
                list.add(
                    PopupNotice(
                        id = key,
                        title = title,
                        body = pBody,
                        status = obj.optString("status", "active").ifBlank { "active" },
                        type = obj.optString("type", "general").ifBlank { "general" },
                        image = image
                    )
                )
            }
            list
        } catch (t: Throwable) {
            t.printStackTrace()
            null
        }
    }

    suspend fun fetchPopups(): List<PopupNotice> = fetchPopupsOrNull() ?: emptyList()

    suspend fun fetchCardsOrNull(path: String): List<ContentCard>? = withContext(Dispatchers.IO) {
        val (okPrimary, bodyPrimary) = executeGetBody("$baseUrl/$path.json")
        var body = bodyPrimary
        var ok = okPrimary

        if ((!ok || body.isNullOrBlank() || body == "null" || body.trim() == "{}") && path == "product_target_sheets") {
            val (okAlt, altBody) = executeGetBody("$baseUrl/target_sheets.json")
            if (okAlt) {
                ok = true
                if (!altBody.isNullOrBlank() && altBody != "null" && altBody.trim() != "{}") {
                    body = altBody
                }
            }
        }

        if (!ok) return@withContext null

        val list = mutableListOf<ContentCard>()
        try {
            val trimmedBody = body?.trim()
            if (trimmedBody.isNullOrBlank() || trimmedBody == "null" || trimmedBody == "{}" || trimmedBody == "[]") {
                return@withContext list
            }

            val rawItems = mutableListOf<Pair<String, JSONObject>>()
            if (trimmedBody.startsWith("[")) {
                val arr = JSONArray(trimmedBody)
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i)
                    if (obj != null) {
                        val itemId = obj.optString("id").ifBlank { "-C$i" }
                        rawItems.add(itemId to obj)
                    }
                }
            } else {
                val json = JSONObject(trimmedBody)
                val keys = json.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val obj = json.optJSONObject(key) ?: continue
                    rawItems.add(key to obj)
                }
            }

            for ((key, obj) in rawItems) {
                val imgList = mutableListOf<String>()
                val imgArr = obj.optJSONArray("images")
                if (imgArr != null) {
                    for (i in 0 until imgArr.length()) {
                        val s = imgArr.optString(i)
                        if (!s.isNullOrBlank() && s != "null") imgList.add(s.trim())
                    }
                } else {
                    val imgObj = obj.optJSONObject("images")
                    if (imgObj != null) {
                        val sKeys = imgObj.keys().asSequence().toList().sortedWith(Comparator { a, b ->
                            val aNum = a.toIntOrNull()
                            val bNum = b.toIntOrNull()
                            if (aNum != null && bNum != null) aNum.compareTo(bNum) else a.compareTo(b)
                        })
                        for (k in sKeys) {
                            val s = imgObj.optString(k)
                            if (!s.isNullOrBlank() && s != "null") imgList.add(s.trim())
                        }
                    } else {
                        val singleImg = obj.optString("images", "")
                        if (singleImg.isNotBlank() && singleImg != "null") {
                            if (singleImg.contains(",") && !singleImg.startsWith("data:") && !singleImg.contains(";base64,")) {
                                singleImg.split(",").map { it.trim() }.filter { it.isNotBlank() }.forEach { imgList.add(it) }
                            } else {
                                imgList.add(singleImg.trim())
                            }
                        }
                    }
                }

                val fallbackImg = listOf(
                    obj.optString("image"),
                    obj.optString("imageUrl"),
                    obj.optString("image_url")
                ).firstOrNull { !it.isNullOrBlank() && it != "null" }?.trim() ?: ""
                if (fallbackImg.isNotBlank() && !imgList.contains(fallbackImg)) {
                    imgList.add(fallbackImg)
                }

                val extractedUrl = listOf(
                    obj.optString("url"),
                    obj.optString("fileUrl"),
                    obj.optString("file_url"),
                    obj.optString("pdfUrl"),
                    obj.optString("pdf"),
                    obj.optString("file"),
                    obj.optString("downloadUrl"),
                    obj.optString("link")
                ).firstOrNull { !it.isNullOrBlank() && it != "null" }?.trim() ?: ""

                val cardTitle = obj.optString("title", "").trim()
                if (cardTitle.isBlank() && extractedUrl.isBlank() && imgList.isEmpty() && fallbackImg.isBlank()) {
                    continue
                }

                val cardId = obj.optString("id").ifBlank { key }
                list.add(
                    ContentCard(
                        id = cardId,
                        title = cardTitle,
                        url = extractedUrl,
                        images = imgList,
                        image = fallbackImg.ifBlank { imgList.firstOrNull() ?: "" }
                    )
                )
            }
            list
        } catch (t: Throwable) {
            t.printStackTrace()
            null
        }
    }

    suspend fun fetchCards(path: String): List<ContentCard> = fetchCardsOrNull(path) ?: emptyList()

    suspend fun fetchSidebarMenusOrNull(): List<SidebarMenuItem>? = withContext(Dispatchers.IO) {
        val (ok, body) = executeGetBody("$baseUrl/sidebar_menus.json")
        if (!ok) return@withContext null
        val list = mutableListOf<SidebarMenuItem>()
        try {
            val trimmed = body?.trim()
            if (trimmed.isNullOrBlank() || trimmed == "null" || trimmed == "{}" || trimmed == "[]") {
                return@withContext list
            }
            val json = JSONObject(trimmed)
            val keys = json.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val obj = json.optJSONObject(key) ?: continue
                val name = obj.optString("name", "").trim()
                val url = obj.optString("url", "").trim()
                if (name.isBlank() && url.isBlank()) continue
                list.add(
                    SidebarMenuItem(
                        id = key,
                        name = name,
                        url = url,
                        icon = obj.optString("icon", "fa-link").ifBlank { "fa-link" },
                        status = obj.optString("status", "active").ifBlank { "active" },
                        allowedRole = obj.optString("allowedRole", "SUPER_ADMIN,DIC").ifBlank { "SUPER_ADMIN,DIC" }
                    )
                )
            }
            list
        } catch (t: Throwable) {
            t.printStackTrace()
            null
        }
    }

    suspend fun fetchSidebarMenus(): List<SidebarMenuItem> = fetchSidebarMenusOrNull() ?: emptyList()

    suspend fun markMenuSeen(menuId: String, employeeId: String) = withContext(Dispatchers.IO) {
        if (menuId.isBlank() || employeeId.isBlank()) return@withContext
        try {
            val json = JSONObject().put(employeeId, true).toString()
            val req = Request.Builder()
                .url("$baseUrl/menus/$menuId/seenBy.json")
                .patch(json.toRequestBody(jsonMedia))
                .build()
            client.newCall(req).execute().use { }
        } catch (t: Throwable) {
            t.printStackTrace()
        }
    }

    suspend fun updateUser(employeeId: String, fullName: String, password: String, profilePic: String?) = withContext(Dispatchers.IO) {
        if (employeeId.isBlank()) return@withContext
        try {
            val json = JSONObject()
            json.put("fullName", fullName)
            if (password.isNotEmpty()) {
                json.put("password", password)
            }
            if (profilePic != null) {
                json.put("profilePic", profilePic)
            }
            val req = Request.Builder()
                .url("$baseUrl/users/$employeeId.json")
                .patch(json.toString().toRequestBody(jsonMedia))
                .build()
            client.newCall(req).execute().use { }
        } catch (t: Throwable) {
            t.printStackTrace()
        }
    }

    suspend fun updatePresence(employeeId: String, fullName: String, role: String) = withContext(Dispatchers.IO) {
        if (employeeId.isBlank()) return@withContext
        try {
            val json = JSONObject()
                .put("employeeId", employeeId)
                .put("fullName", fullName)
                .put("role", role)
                .put("timestamp", System.currentTimeMillis() / 1000)
                .toString()
            val req = Request.Builder()
                .url("$baseUrl/online_users/$employeeId.json")
                .put(json.toRequestBody(jsonMedia))
                .build()
            client.newCall(req).execute().use { }
        } catch (t: Throwable) {
            t.printStackTrace()
        }
    }

    // Admin operations
    suspend fun saveMenuItem(menu: MenuItem): Boolean = withContext(Dispatchers.IO) {
        val cleanTitle = menu.title.trim()
        if (cleanTitle.isBlank()) return@withContext false
        try {
            val normalizedGroup = normalizeMenuGroup(menu.group)
            val json = JSONObject()
                .put("group", normalizedGroup)
                .put("title", cleanTitle)
                .put("icon", menu.icon)
                .put("url", menu.url)
                .put("fileUrl", menu.url)
                .put("allowedRole", menu.allowedRole)
                .put("month", menu.month)
                .put("date", menu.date)
                .put("color", menu.color)
                .put("isPinned", menu.isPinned)
                .put("status", menu.status)

            val arr = JSONArray()
            menu.images.forEach { arr.put(it) }
            json.put("images", arr)
            if (menu.images.isNotEmpty()) {
                json.put("image", menu.images[0])
            }

            val targetUrl = if (menu.id.isNotEmpty()) "$baseUrl/menus/${menu.id}.json" else "$baseUrl/menus.json"
            val req = if (menu.id.isNotEmpty()) {
                Request.Builder().url(targetUrl).put(json.toString().toRequestBody(jsonMedia)).build()
            } else {
                Request.Builder().url(targetUrl).post(json.toString().toRequestBody(jsonMedia)).build()
            }
            client.newCall(req).execute().use { it.isSuccessful }
        } catch (t: Throwable) {
            t.printStackTrace()
            false
        }
    }

    fun openMenusEventStream(): okhttp3.Call {
        val streamClient = client.newBuilder()
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()
        val req = Request.Builder()
            .url("$baseUrl/menus.json")
            .header("Accept", "text/event-stream")
            .build()
        return streamClient.newCall(req)
    }

    suspend fun deleteMenuItem(menuId: String): Boolean = withContext(Dispatchers.IO) {
        if (menuId.isBlank()) return@withContext false
        try {
            val req = Request.Builder().url("$baseUrl/menus/$menuId.json").delete().build()
            client.newCall(req).execute().use { it.isSuccessful }
        } catch (t: Throwable) {
            t.printStackTrace()
            false
        }
    }

    suspend fun saveUser(user: User): Boolean = withContext(Dispatchers.IO) {
        val cleanId = user.employeeId.trim().uppercase()
        if (cleanId.isBlank()) return@withContext false
        try {
            val json = JSONObject()
                .put("employeeId", cleanId)
                .put("fullName", user.fullName.trim())
                .put("password", user.password)
                .put("role", user.role)
                .put("status", user.status)
                .put("profilePic", user.profilePic)
            val req = Request.Builder()
                .url("$baseUrl/users/$cleanId.json")
                .put(json.toString().toRequestBody(jsonMedia))
                .build()
            client.newCall(req).execute().use { it.isSuccessful }
        } catch (t: Throwable) {
            t.printStackTrace()
            false
        }
    }

    suspend fun deleteUser(employeeId: String): Boolean = withContext(Dispatchers.IO) {
        if (employeeId.isBlank()) return@withContext false
        try {
            val req = Request.Builder().url("$baseUrl/users/$employeeId.json").delete().build()
            client.newCall(req).execute().use { it.isSuccessful }
        } catch (t: Throwable) {
            t.printStackTrace()
            false
        }
    }

    suspend fun saveSlider(slider: SliderItem): Boolean = withContext(Dispatchers.IO) {
        try {
            val json = JSONObject()
                .put("title", slider.title.trim())
                .put("image", slider.image.trim())
            val targetUrl = if (slider.id.isNotEmpty()) "$baseUrl/sliders/${slider.id}.json" else "$baseUrl/sliders.json"
            val req = if (slider.id.isNotEmpty()) {
                Request.Builder().url(targetUrl).put(json.toString().toRequestBody(jsonMedia)).build()
            } else {
                Request.Builder().url(targetUrl).post(json.toString().toRequestBody(jsonMedia)).build()
            }
            client.newCall(req).execute().use { it.isSuccessful }
        } catch (t: Throwable) {
            t.printStackTrace()
            false
        }
    }

    suspend fun deleteSlider(id: String): Boolean = withContext(Dispatchers.IO) {
        if (id.isBlank()) return@withContext false
        try {
            val req = Request.Builder().url("$baseUrl/sliders/$id.json").delete().build()
            client.newCall(req).execute().use { it.isSuccessful }
        } catch (t: Throwable) {
            t.printStackTrace()
            false
        }
    }

    suspend fun saveNotice(text: String, id: String = ""): Boolean = withContext(Dispatchers.IO) {
        if (text.trim().isBlank()) return@withContext false
        try {
            val json = JSONObject().put("text", text.trim())
            val targetUrl = if (id.isNotEmpty()) "$baseUrl/notices/$id.json" else "$baseUrl/notices.json"
            val req = if (id.isNotEmpty()) {
                Request.Builder().url(targetUrl).put(json.toString().toRequestBody(jsonMedia)).build()
            } else {
                Request.Builder().url(targetUrl).post(json.toString().toRequestBody(jsonMedia)).build()
            }
            client.newCall(req).execute().use { it.isSuccessful }
        } catch (t: Throwable) {
            t.printStackTrace()
            false
        }
    }

    suspend fun deleteNotice(id: String): Boolean = withContext(Dispatchers.IO) {
        if (id.isBlank()) return@withContext false
        try {
            val req = Request.Builder().url("$baseUrl/notices/$id.json").delete().build()
            client.newCall(req).execute().use { it.isSuccessful }
        } catch (t: Throwable) {
            t.printStackTrace()
            false
        }
    }

    suspend fun savePopup(popup: PopupNotice): Boolean = withContext(Dispatchers.IO) {
        try {
            val json = JSONObject()
                .put("title", popup.title.trim())
                .put("body", popup.body.trim())
                .put("status", popup.status)
                .put("type", popup.type)
                .put("image", popup.image.trim())
            val targetUrl = if (popup.id.isNotEmpty()) "$baseUrl/popup_notices/${popup.id}.json" else "$baseUrl/popup_notices.json"
            val req = if (popup.id.isNotEmpty()) {
                Request.Builder().url(targetUrl).put(json.toString().toRequestBody(jsonMedia)).build()
            } else {
                Request.Builder().url(targetUrl).post(json.toString().toRequestBody(jsonMedia)).build()
            }
            client.newCall(req).execute().use { it.isSuccessful }
        } catch (t: Throwable) {
            t.printStackTrace()
            false
        }
    }

    suspend fun deletePopup(id: String): Boolean = withContext(Dispatchers.IO) {
        if (id.isBlank()) return@withContext false
        try {
            val req = Request.Builder().url("$baseUrl/popup_notices/$id.json").delete().build()
            client.newCall(req).execute().use { it.isSuccessful }
        } catch (t: Throwable) {
            t.printStackTrace()
            false
        }
    }

    suspend fun saveContentCard(path: String, card: ContentCard): Boolean = withContext(Dispatchers.IO) {
        if (card.title.trim().isBlank()) return@withContext false
        try {
            val json = JSONObject()
                .put("id", card.id)
                .put("title", card.title.trim())
                .put("url", card.url)
                .put("fileUrl", card.url)
                .put("file_url", card.url)
                .put("pdfUrl", card.url)
                .put("image", card.image.ifBlank { card.images.firstOrNull() ?: "" })
                .put("imageUrl", card.image.ifBlank { card.images.firstOrNull() ?: "" })

            val arr = JSONArray()
            card.images.forEach { arr.put(it) }
            json.put("images", arr)

            val targetUrl = if (card.id.isNotEmpty()) "$baseUrl/$path/${card.id}.json" else "$baseUrl/$path.json"
            val req = if (card.id.isNotEmpty()) {
                Request.Builder().url(targetUrl).put(json.toString().toRequestBody(jsonMedia)).build()
            } else {
                Request.Builder().url(targetUrl).post(json.toString().toRequestBody(jsonMedia)).build()
            }
            val isSuccess = client.newCall(req).execute().use { it.isSuccessful }

            if (path == "product_target_sheets" && card.id.isNotEmpty()) {
                try {
                    val altUrl = "$baseUrl/target_sheets/${card.id}.json"
                    val altReq = Request.Builder().url(altUrl).put(json.toString().toRequestBody(jsonMedia)).build()
                    client.newCall(altReq).execute().use { }
                } catch (_: Throwable) {}
            }

            isSuccess
        } catch (t: Throwable) {
            t.printStackTrace()
            false
        }
    }

    suspend fun deleteContentCard(path: String, id: String): Boolean = withContext(Dispatchers.IO) {
        if (id.isBlank()) return@withContext false
        try {
            val req = Request.Builder().url("$baseUrl/$path/$id.json").delete().build()
            val success = client.newCall(req).execute().use { it.isSuccessful }
            if (path == "product_target_sheets") {
                try {
                    val altReq = Request.Builder().url("$baseUrl/target_sheets/$id.json").delete().build()
                    client.newCall(altReq).execute().use { }
                } catch (_: Throwable) {}
            }
            success
        } catch (t: Throwable) {
            t.printStackTrace()
            false
        }
    }

    suspend fun saveSidebarMenu(menu: SidebarMenuItem): Boolean = withContext(Dispatchers.IO) {
        if (menu.name.trim().isBlank()) return@withContext false
        try {
            val json = JSONObject()
                .put("name", menu.name.trim())
                .put("url", menu.url.trim())
                .put("icon", menu.icon)
                .put("status", menu.status)
                .put("allowedRole", menu.allowedRole)
            val targetUrl = if (menu.id.isNotEmpty()) "$baseUrl/sidebar_menus/${menu.id}.json" else "$baseUrl/sidebar_menus.json"
            val req = if (menu.id.isNotEmpty()) {
                Request.Builder().url(targetUrl).put(json.toString().toRequestBody(jsonMedia)).build()
            } else {
                Request.Builder().url(targetUrl).post(json.toString().toRequestBody(jsonMedia)).build()
            }
            client.newCall(req).execute().use { it.isSuccessful }
        } catch (t: Throwable) {
            t.printStackTrace()
            false
        }
    }

    suspend fun deleteSidebarMenu(id: String): Boolean = withContext(Dispatchers.IO) {
        if (id.isBlank()) return@withContext false
        try {
            val req = Request.Builder().url("$baseUrl/sidebar_menus/$id.json").delete().build()
            client.newCall(req).execute().use { it.isSuccessful }
        } catch (t: Throwable) {
            t.printStackTrace()
            false
        }
    }

    suspend fun fetchNotificationsOrNull(): List<NotificationItem>? = withContext(Dispatchers.IO) {
        val (ok, body) = executeGetBody("$baseUrl/notifications.json")
        if (!ok) return@withContext null
        val list = mutableListOf<NotificationItem>()
        try {
            val trimmed = body?.trim()
            if (trimmed.isNullOrBlank() || trimmed == "null" || trimmed == "{}" || trimmed == "[]") {
                return@withContext list
            }
            val json = JSONObject(trimmed)
            val keys = json.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val obj = json.optJSONObject(key) ?: continue

                val readMap = mutableMapOf<String, Boolean>()
                val readObj = obj.optJSONObject("readBy")
                if (readObj != null) {
                    val rKeys = readObj.keys()
                    while (rKeys.hasNext()) {
                        val rk = rKeys.next()
                        readMap[rk] = readObj.optBoolean(rk, true)
                    }
                }

                list.add(
                    NotificationItem(
                        id = key,
                        title = obj.optString("title", ""),
                        message = obj.optString("message", ""),
                        timestamp = obj.optLong("timestamp", System.currentTimeMillis()),
                        dateFormatted = obj.optString("dateFormatted", ""),
                        targetRole = obj.optString("targetRole", "ALL").ifBlank { "ALL" },
                        type = obj.optString("type", "info").ifBlank { "info" },
                        senderName = obj.optString("senderName", "Super Admin"),
                        targetUrl = obj.optString("targetUrl", ""),
                        readBy = readMap
                    )
                )
            }
            list.sortedByDescending { it.timestamp }
        } catch (t: Throwable) {
            t.printStackTrace()
            null
        }
    }

    suspend fun fetchNotifications(): List<NotificationItem> = fetchNotificationsOrNull() ?: emptyList()

    suspend fun saveNotification(item: NotificationItem): Boolean = withContext(Dispatchers.IO) {
        try {
            val json = JSONObject()
                .put("title", item.title)
                .put("message", item.message)
                .put("timestamp", item.timestamp)
                .put("dateFormatted", item.dateFormatted)
                .put("targetRole", item.targetRole)
                .put("type", item.type)
                .put("senderName", item.senderName)
                .put("targetUrl", item.targetUrl)

            val readObj = JSONObject()
            item.readBy.forEach { (k, v) -> readObj.put(k, v) }
            json.put("readBy", readObj)

            val targetUrl = if (item.id.isNotEmpty()) "$baseUrl/notifications/${item.id}.json" else "$baseUrl/notifications.json"
            val req = if (item.id.isNotEmpty()) {
                Request.Builder().url(targetUrl).put(json.toString().toRequestBody(jsonMedia)).build()
            } else {
                Request.Builder().url(targetUrl).post(json.toString().toRequestBody(jsonMedia)).build()
            }
            client.newCall(req).execute().use { it.isSuccessful }
        } catch (t: Throwable) {
            t.printStackTrace()
            false
        }
    }

    suspend fun deleteNotification(id: String): Boolean = withContext(Dispatchers.IO) {
        if (id.isBlank()) return@withContext false
        try {
            val req = Request.Builder().url("$baseUrl/notifications/$id.json").delete().build()
            client.newCall(req).execute().use { it.isSuccessful }
        } catch (t: Throwable) {
            t.printStackTrace()
            false
        }
    }

    suspend fun markNotificationRead(notificationId: String, empId: String): Boolean = withContext(Dispatchers.IO) {
        if (notificationId.isBlank() || empId.isBlank()) return@withContext false
        try {
            val req = Request.Builder()
                .url("$baseUrl/notifications/$notificationId/readBy/$empId.json")
                .put("true".toRequestBody(jsonMedia))
                .build()
            client.newCall(req).execute().use { it.isSuccessful }
        } catch (t: Throwable) {
            t.printStackTrace()
            false
        }
    }

    // -------------------------------------------------------------
    // Live Field Camera Verification & Check-in Methods
    // -------------------------------------------------------------

    suspend fun requestCameraVerification(
        targetEmpId: String,
        targetName: String,
        adminName: String = "Super Admin"
    ): Boolean = withContext(Dispatchers.IO) {
        val cleanEmp = targetEmpId.trim().uppercase()
        if (cleanEmp.isBlank()) return@withContext false
        try {
            val json = JSONObject()
                .put("id", cleanEmp)
                .put("employeeId", cleanEmp)
                .put("employeeName", targetName)
                .put("requestedBy", adminName)
                .put("requestedAt", System.currentTimeMillis())
                .put("status", "pending")
                .put("capturedImage", "")
                .put("capturedAt", 0L)
                .put("locationText", "")
                .put("note", "")

            val req = Request.Builder()
                .url("$baseUrl/camera_verifications/$cleanEmp.json")
                .put(json.toString().toRequestBody(jsonMedia))
                .build()
            client.newCall(req).execute().use { it.isSuccessful }
        } catch (t: Throwable) {
            t.printStackTrace()
            false
        }
    }

    suspend fun fetchCameraVerification(empId: String): CameraVerification? = withContext(Dispatchers.IO) {
        val cleanEmp = empId.trim().uppercase()
        if (cleanEmp.isBlank()) return@withContext null
        try {
            val (ok, body) = executeGetBody("$baseUrl/camera_verifications/$cleanEmp.json")
            if (!ok || body.isNullOrBlank() || body.trim() == "null") return@withContext null

            val obj = JSONObject(body.trim())
            CameraVerification(
                id = obj.optString("id", cleanEmp),
                employeeId = obj.optString("employeeId", cleanEmp),
                employeeName = obj.optString("employeeName", ""),
                requestedBy = obj.optString("requestedBy", "Super Admin"),
                requestedAt = obj.optLong("requestedAt", 0L),
                status = obj.optString("status", "pending"),
                capturedImage = obj.optString("capturedImage", ""),
                capturedAt = obj.optLong("capturedAt", 0L),
                locationText = obj.optString("locationText", ""),
                note = obj.optString("note", "")
            )
        } catch (t: Throwable) {
            t.printStackTrace()
            null
        }
    }

    suspend fun submitCameraVerification(
        empId: String,
        imageBase64: String,
        locationText: String
    ): Boolean = withContext(Dispatchers.IO) {
        val cleanEmp = empId.trim().uppercase()
        if (cleanEmp.isBlank()) return@withContext false
        try {
            val json = JSONObject()
                .put("status", "submitted")
                .put("capturedImage", imageBase64)
                .put("capturedAt", System.currentTimeMillis())
                .put("locationText", locationText)

            val req = Request.Builder()
                .url("$baseUrl/camera_verifications/$cleanEmp.json")
                .patch(json.toString().toRequestBody(jsonMedia))
                .build()
            client.newCall(req).execute().use { it.isSuccessful }
        } catch (t: Throwable) {
            t.printStackTrace()
            false
        }
    }

    suspend fun updateCameraVerificationStatus(
        empId: String,
        status: String,
        note: String = ""
    ): Boolean = withContext(Dispatchers.IO) {
        val cleanEmp = empId.trim().uppercase()
        if (cleanEmp.isBlank()) return@withContext false
        try {
            val json = JSONObject().put("status", status)
            if (note.isNotBlank()) json.put("note", note)

            val req = Request.Builder()
                .url("$baseUrl/camera_verifications/$cleanEmp.json")
                .patch(json.toString().toRequestBody(jsonMedia))
                .build()
            client.newCall(req).execute().use { it.isSuccessful }
        } catch (t: Throwable) {
            t.printStackTrace()
            false
        }
    }

    suspend fun deleteCameraVerification(empId: String): Boolean = withContext(Dispatchers.IO) {
        val cleanEmp = empId.trim().uppercase()
        if (cleanEmp.isBlank()) return@withContext false
        try {
            val req = Request.Builder()
                .url("$baseUrl/camera_verifications/$cleanEmp.json")
                .delete()
                .build()
            client.newCall(req).execute().use { it.isSuccessful }
        } catch (t: Throwable) {
            t.printStackTrace()
            false
        }
    }

    suspend fun fetchAllCameraVerificationsOrNull(): List<CameraVerification>? = withContext(Dispatchers.IO) {
        val (ok, body) = executeGetBody("$baseUrl/camera_verifications.json")
        if (!ok) return@withContext null
        val list = mutableListOf<CameraVerification>()
        try {
            val trimmed = body?.trim()
            if (trimmed.isNullOrBlank() || trimmed == "null" || trimmed == "{}" || trimmed == "[]") {
                return@withContext list
            }
            val json = JSONObject(trimmed)
            val keys = json.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val obj = json.optJSONObject(key) ?: continue
                list.add(
                    CameraVerification(
                        id = key,
                        employeeId = obj.optString("employeeId", key),
                        employeeName = obj.optString("employeeName", ""),
                        requestedBy = obj.optString("requestedBy", "Super Admin"),
                        requestedAt = obj.optLong("requestedAt", 0L),
                        status = obj.optString("status", "pending"),
                        capturedImage = obj.optString("capturedImage", ""),
                        capturedAt = obj.optLong("capturedAt", 0L),
                        locationText = obj.optString("locationText", ""),
                        note = obj.optString("note", "")
                    )
                )
            }
            list.sortedByDescending { it.requestedAt }
        } catch (t: Throwable) {
            t.printStackTrace()
            null
        }
    }

    suspend fun fetchAllCameraVerifications(): List<CameraVerification> = fetchAllCameraVerificationsOrNull() ?: emptyList()
}

