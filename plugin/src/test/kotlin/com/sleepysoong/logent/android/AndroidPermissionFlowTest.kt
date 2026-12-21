package com.sleepysoong.logent.android

import com.sleepysoong.logent.plugin.ToolAccess
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidPermissionFlowTest {
    @Test
    fun `위치 권한 요청이 실패하면 두 번째 요청을 보내지 않고 이유를 보존한다`() = runBlocking {
        val requested = mutableListOf<String>()
        val result = ensureLocationPermissionWith(
            hasAnyLocationPermission = { false },
            requestPermission = { permission ->
                requested += permission
                Result.failure(IllegalStateException("권한 요청 응답을 받지 못했어요."))
            },
        )
        assertEquals(listOf(AndroidPermissions.ACCESS_FINE_LOCATION), requested)
        assertNotNull(result)
        assertTrue(result!!.isError)
        assertTrue(result.text.contains("권한 요청 응답을 받지 못했어요."))
    }

    @Test
    fun `위치 권한 요청이 거부되면 두 번째 대화상자를 띄우지 않는다`() = runBlocking {
        val requested = mutableListOf<String>()
        val result = ensureLocationPermissionWith(
            hasAnyLocationPermission = { false },
            requestPermission = { permission ->
                requested += permission
                Result.success(false)
            },
        )
        assertEquals(listOf(AndroidPermissions.ACCESS_FINE_LOCATION), requested)
        assertNotNull(result)
        assertTrue(result!!.isError)
        assertTrue(result.text.contains("위치 권한이 필요해요."))
    }

    @Test
    fun `위치 권한 요청 뒤 대략적 위치라도 허용되면 성공한다`() = runBlocking {
        var granted = false
        val requested = mutableListOf<String>()
        val result = ensureLocationPermissionWith(
            hasAnyLocationPermission = { granted },
            requestPermission = { permission ->
                requested += permission
                granted = true
                Result.success(false)
            },
        )
        assertEquals(listOf(AndroidPermissions.ACCESS_FINE_LOCATION), requested)
        assertNull(result)
    }

    @Test
    fun `일반 런타임 권한 실패는 호스트 이유와 설정 안내를 함께 돌려준다`() = runBlocking {
        val result = ensurePermissionWith(
            permission = AndroidPermissions.READ_SMS,
            guidance = "설정에서 문자 권한을 허용해 주세요.",
            isGranted = { false },
            requestPermission = { Result.failure(IllegalStateException("백그라운드에서는 권한 화면을 띄울 수 없어요.")) },
        )
        assertNotNull(result)
        assertTrue(result!!.isError)
        assertTrue(result.text.contains("백그라운드에서는 권한 화면을 띄울 수 없어요."))
        assertTrue(result.text.contains("설정에서 문자 권한을 허용해 주세요."))
    }

    @Test
    fun `위치와 알림 도구는 UI 접근 권한으로 선언된다`() {
        val toolsByName = AndroidPlugin().tools().associateBy { it.name }
        assertEquals(setOf(ToolAccess.UI), toolsByName.getValue("android_location").access)
        assertEquals(setOf(ToolAccess.UI), toolsByName.getValue("android_notifications").access)
    }
}
