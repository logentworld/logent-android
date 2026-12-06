package com.sleepysoong.logent.android

import android.content.ContentUris
import android.content.Context
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.provider.Telephony
import android.telephony.SmsManager
import com.sleepysoong.logent.plugin.ToolResult
import com.sleepysoong.logent.plugin.text
import com.sleepysoong.logent.plugin.integer
import java.time.ZoneId
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** `android_contacts`의 구현이에요. 추가·열기는 사용자가 확인하는 편집 화면을 써요. */
internal suspend fun AndroidTools.contacts(arguments: JsonObject): ToolResult = safe {
    val context = requireContext()
    when (val action = arguments.text("action")?.trim()?.lowercase()) {
        "search" -> searchContacts(context, arguments)
        "add" -> addContact(arguments)
        "open" -> startOrResult(contactsOpenPlan(), "연락처 앱을 열었어요.")
        null, "" -> toolError("action이 필요해요. search, add, open 중 하나를 쓰세요.")
        else -> toolError("지원하지 않는 action이에요: $action. search, add, open 중 하나를 쓰세요.")
    }
}

private suspend fun AndroidTools.searchContacts(context: Context, arguments: JsonObject): ToolResult {
    val name = arguments.text("name")?.trim()?.takeIf { it.isNotEmpty() }
    val phone = arguments.text("phone")?.trim()?.takeIf { it.isNotEmpty() }
    if (name == null && phone == null) {
        return toolError("name이나 phone 중 하나는 필요해요.")
    }
    val limit = (arguments.integer("limit") ?: DEFAULT_CONTACT_LIMIT).coerceIn(1, MAX_CONTACT_LIMIT)
    ensureContactsPermission()?.let { return it }
    val namePattern = name?.let { "%$it%" }
    val phonePattern = phone?.let { "%${normalizePhoneAddress(it) ?: it}%" }
    val selection: String
    val selectionArgs: Array<String>
    when {
        namePattern != null && phonePattern != null -> {
            selection = "display_name LIKE ? OR data1 LIKE ?"
            selectionArgs = arrayOf(namePattern, phonePattern)
        }
        namePattern != null -> {
            selection = "display_name LIKE ?"
            selectionArgs = arrayOf(namePattern)
        }
        phonePattern != null -> {
            selection = "data1 LIKE ?"
            selectionArgs = arrayOf(phonePattern)
        }
        else -> return toolError("name이나 phone 중 하나는 필요해요.")
    }
    val cursor = context.contentResolver.query(
        ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
        CONTACTS_PROJECTION,
        selection,
        selectionArgs,
        "display_name ASC",
    ) ?: return toolError("연락처 공급자에 질의하지 못했어요. 기기 정책을 확인해 주세요.")

    val results = cursor.use { rows ->
        val nameIndex = rows.getColumnIndexOrThrow("display_name")
        val numberIndex = rows.getColumnIndexOrThrow("data1")
        val idIndex = rows.getColumnIndexOrThrow("contact_id")
        val seen = HashSet<String>(limit * 2)
        buildJsonArray {
            var count = 0
            while (count < limit && rows.moveToNext()) {
                val contactId = rows.getLong(idIndex)
                val number = rows.getString(numberIndex).orEmpty()
                if (!seen.add("$contactId|$number")) continue
                add(
                    buildJsonObject {
                        put("contactId", contactId)
                        put("name", rows.getString(nameIndex).orEmpty())
                        put("phone", number)
                    },
                )
                count++
            }
        }
    }
    return ToolResult(
        buildJsonObject {
            put("count", results.size)
            put("contacts", results)
        }.toString(),
    )
}

private suspend fun AndroidTools.ensureContactsPermission(): ToolResult? = ensurePermission(
    AndroidPermissions.READ_CONTACTS,
    "설정 → 앱 → Logent → 권한에서 연락처 접근을 허용해 주세요.",
)

private fun AndroidTools.addContact(arguments: JsonObject): ToolResult {
    val name = arguments.text("name")?.trim()
        ?: return toolError("name이 필요해요.")
    if (name.isEmpty()) return toolError("name이 필요해요.")
    if (name.length > 200) return toolError("name은 200자 이하여야 해요.")
    val phoneInput = arguments.text("phone")?.trim()?.takeIf { it.isNotEmpty() }
    val phone = phoneInput?.let {
        normalizePhoneAddress(it)
            ?: return toolError("전화번호 형식이 올바르지 않아요. 숫자와 앞자리 +만 쓸 수 있어요.")
    }
    val email = arguments.text("email")?.trim()?.takeIf { it.isNotEmpty() }
    if (email != null && email.length > 320) return toolError("email은 320자 이하여야 해요.")
    return startOrResult(
        contactInsertPlan(name, phone, email),
        "연락처 편집 화면을 열었어요. 저장은 사용자가 확인해야 해요.",
    )
}

/** `android_calendar`의 구현이에요. 조회는 READ_CALENDAR가 필요하고 추가는 편집 화면을 열어요. */
internal suspend fun AndroidTools.calendar(arguments: JsonObject): ToolResult = safe {
    val context = requireContext()
    when (val action = arguments.text("action")?.trim()?.lowercase()) {
        "list" -> listEvents(context, arguments)
        "add" -> addEvent(arguments)
        "open" -> startOrResult(calendarOpenPlan(System.currentTimeMillis()), "캘린더 앱을 열었어요.")
        null, "" -> toolError("action이 필요해요. list, add, open 중 하나를 쓰세요.")
        else -> toolError("지원하지 않는 action이에요: $action. list, add, open 중 하나를 쓰세요.")
    }
}

private suspend fun AndroidTools.listEvents(context: Context, arguments: JsonObject): ToolResult {
    val range = when (
        val result = resolveListRange(
            from = arguments.long("from"),
            to = arguments.long("to"),
            now = System.currentTimeMillis(),
        )
    ) {
        is RangeResult.Invalid -> return toolError(result.message)
        is RangeResult.Valid -> result.range
    }
    val limit = (arguments.integer("limit") ?: DEFAULT_EVENT_LIMIT).coerceIn(1, MAX_EVENT_LIMIT)
    ensureCalendarPermission()?.let { return it }
    val builder = CalendarContract.Instances.CONTENT_URI.buildUpon()
    ContentUris.appendId(builder, range.from)
    ContentUris.appendId(builder, range.to)
    val cursor = context.contentResolver.query(
        builder.build(),
        CALENDAR_PROJECTION,
        null,
        null,
        "begin ASC",
    ) ?: return toolError("캘린더 공급자에 질의하지 못했어요. 기기 정책을 확인해 주세요.")

    val zone = ZoneId.systemDefault()
    val results = cursor.use { rows ->
        val titleIndex = rows.getColumnIndexOrThrow("title")
        val beginIndex = rows.getColumnIndexOrThrow("begin")
        val endIndex = rows.getColumnIndexOrThrow("end")
        val allDayIndex = rows.getColumnIndexOrThrow("allDay")
        val locationIndex = rows.getColumnIndexOrThrow("eventLocation")
        val calendarIndex = rows.getColumnIndexOrThrow("calendar_displayName")
        buildJsonArray {
            var count = 0
            while (count < limit && rows.moveToNext()) {
                val begin = rows.getLong(beginIndex)
                val end = rows.getLong(endIndex)
                add(
                    buildJsonObject {
                        put("title", rows.getString(titleIndex).orEmpty())
                        put("start", begin)
                        put("end", end)
                        put("startText", formatTimestamp(begin, zone))
                        put("endText", formatTimestamp(end, zone))
                        put("allDay", rows.getInt(allDayIndex) != 0)
                        put("location", rows.getString(locationIndex).orEmpty())
                        put("calendar", rows.getString(calendarIndex).orEmpty())
                    },
                )
                count++
            }
        }
    }
    return ToolResult(
        buildJsonObject {
            put("from", range.from)
            put("to", range.to)
            put("events", results)
        }.toString(),
    )
}

private suspend fun AndroidTools.ensureCalendarPermission(): ToolResult? = ensurePermission(
    AndroidPermissions.READ_CALENDAR,
    "설정 → 앱 → Logent → 권한에서 캘린더 접근을 허용해 주세요.",
)

private fun AndroidTools.addEvent(arguments: JsonObject): ToolResult {
    val title = arguments.text("title")?.trim()
        ?: return toolError("title이 필요해요.")
    if (title.isEmpty()) return toolError("title이 필요해요.")
    if (title.length > 200) return toolError("title은 200자 이하여야 해요.")
    val description = arguments.text("description")?.trim()?.takeIf { it.isNotEmpty() }
    if (description != null && description.length > 2000) {
        return toolError("description은 2000자 이하여야 해요.")
    }
    val range = when (
        val result = resolveEventRange(
            start = arguments.long("start"),
            end = arguments.long("end"),
            now = System.currentTimeMillis(),
        )
    ) {
        is RangeResult.Invalid -> return toolError(result.message)
        is RangeResult.Valid -> result.range
    }
    return startOrResult(
        calendarInsertPlan(title, range.from, range.to, description),
        "캘린더 편집 화면을 열었어요. 저장은 사용자가 확인해야 해요.",
    )
}

/** `android_sms`의 구현이에요. 목록·전송은 권한이 필요하고 작성은 권한 없이 열어요. */
internal suspend fun AndroidTools.sms(arguments: JsonObject): ToolResult = safe {
    val context = requireContext()
    when (val action = arguments.text("action")?.trim()?.lowercase()) {
        "list" -> listSms(context, arguments)
        "send" -> sendSms(context, arguments)
        "compose" -> composeSms(arguments)
        "open" -> startOrResult(messagingAppPlan(), "기본 문자 앱을 열었어요.")
        null, "" -> toolError("action이 필요해요. list, send, compose, open 중 하나를 쓰세요.")
        else -> toolError("지원하지 않는 action이에요: $action. list, send, compose, open 중 하나를 쓰세요.")
    }
}

private suspend fun AndroidTools.listSms(context: Context, arguments: JsonObject): ToolResult {
    val thread = arguments.long("thread")
    val address = arguments.text("address")?.trim()?.takeIf { it.isNotEmpty() }
    val limit = (arguments.integer("limit") ?: DEFAULT_SMS_LIMIT).coerceIn(1, SMS_LIST_MAX)
    if (thread != null && thread < 0) return toolError("thread는 0 이상의 숫자여야 해요.")
    val selection: String?
    val selectionArgs: Array<String>?
    if (thread != null && address != null) {
        val normalized = normalizePhoneAddress(address) ?: address
        selection = "thread_id = ? AND address LIKE ?"
        selectionArgs = arrayOf(thread.toString(), "%$normalized%")
    } else if (thread != null) {
        selection = "thread_id = ?"
        selectionArgs = arrayOf(thread.toString())
    } else if (address != null) {
        val normalized = normalizePhoneAddress(address) ?: address
        selection = "address LIKE ?"
        selectionArgs = arrayOf("%$normalized%")
    } else {
        selection = null
        selectionArgs = null
    }
    ensurePermission(
        AndroidPermissions.READ_SMS,
        "설정 → 앱 → Logent → 권한에서 문자 접근을 허용해 주세요. " +
            "Logent가 기본 문자 앱이 아니면 Android가 문자 읽기를 제한할 수 있어요.",
    )?.let { return it }
    val cursor = context.contentResolver.query(
        Telephony.Sms.Inbox.CONTENT_URI,
        SMS_PROJECTION,
        selection,
        selectionArgs,
        "date DESC",
    ) ?: return toolError("문자 공급자에 질의하지 못했어요. 기기 정책을 확인해 주세요.")

    val zone = ZoneId.systemDefault()
    val results = cursor.use { rows ->
        val addressIndex = rows.getColumnIndexOrThrow("address")
        val dateIndex = rows.getColumnIndexOrThrow("date")
        val bodyIndex = rows.getColumnIndexOrThrow("body")
        val typeIndex = rows.getColumnIndexOrThrow("type")
        buildJsonArray {
            var count = 0
            while (count < limit && rows.moveToNext()) {
                val date = rows.getLong(dateIndex)
                val body = rows.getString(bodyIndex).orEmpty()
                add(
                    buildJsonObject {
                        put("address", rows.getString(addressIndex).orEmpty())
                        put("date", date)
                        put("dateText", formatTimestamp(date, zone))
                        put("direction", smsDirection(rows.getInt(typeIndex)))
                        put("body", truncateBody(body))
                    },
                )
                count++
            }
        }
    }
    return ToolResult(
        buildJsonObject {
            put("count", results.size)
            put("messages", results)
        }.toString(),
    )
}

private fun smsDirection(type: Int): String = when (type) {
    Telephony.Sms.MESSAGE_TYPE_INBOX -> "received"
    Telephony.Sms.MESSAGE_TYPE_SENT -> "sent"
    Telephony.Sms.MESSAGE_TYPE_DRAFT -> "draft"
    Telephony.Sms.MESSAGE_TYPE_FAILED -> "failed"
    Telephony.Sms.MESSAGE_TYPE_QUEUED -> "queued"
    Telephony.Sms.MESSAGE_TYPE_OUTBOX -> "outbox"
    else -> "unknown"
}

private suspend fun AndroidTools.sendSms(context: Context, arguments: JsonObject): ToolResult {
    val request = validateSms(arguments.text("to"), arguments.text("body"))
    if (request is SmsRequest.Invalid) return toolError(request.message)
    val valid = request as SmsRequest.Valid
    ensurePermission(
        AndroidPermissions.SEND_SMS,
        "설정 → 앱 → Logent → 권한에서 문자 보내기를 허용해 주세요. " +
            "Logent가 기본 문자 앱이 아니면 Android가 문자 전송을 제한할 수 있어요.",
    )?.let { return it }
    val manager = context.getSystemService(SmsManager::class.java)
        ?: @Suppress("DEPRECATION") SmsManager.getDefault()
    val parts = manager.divideMessage(valid.body)
    if (parts.size <= 1) {
        manager.sendTextMessage(valid.address, null, valid.body, null, null)
    } else {
        manager.sendMultipartTextMessage(valid.address, null, parts, null, null)
    }
    return ToolResult(
        "문자를 전송했어요. 받는 번호: ${valid.address}, ${valid.body.length}자, " +
            "${parts.size}개 메시지로 나눠 보냈어요. 이 동작은 되돌릴 수 없어요.",
    )
}

private fun AndroidTools.composeSms(arguments: JsonObject): ToolResult {
    val address = arguments.text("to")?.trim()?.takeIf { it.isNotEmpty() }
    val body = arguments.text("body")
    return startOrResult(
        smsComposePlan(address, body),
        "문자 작성 화면을 열었어요. 전송은 사용자가 직접 확인해야 해요.",
    )
}

private val CONTACTS_PROJECTION = arrayOf("display_name", "data1", "contact_id")
private val CALENDAR_PROJECTION =
    arrayOf("title", "begin", "end", "allDay", "eventLocation", "calendar_displayName")
private val SMS_PROJECTION = arrayOf("address", "date", "body", "type")

private const val DEFAULT_CONTACT_LIMIT = 20
private const val MAX_CONTACT_LIMIT = 50
private const val DEFAULT_EVENT_LIMIT = 20
private const val MAX_EVENT_LIMIT = 100
private const val DEFAULT_SMS_LIMIT = 20
