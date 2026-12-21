package com.sleepysoong.logent.android

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import com.sleepysoong.logent.plugin.PluginHost
import com.sleepysoong.logent.plugin.ToolResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException

/**
 * 플러그인이 Android 프레임워크와 만나는 유일한 지점이에요.
 *
 * 도구 구현은 `AndroidTools` 확장 함수로 나누고, 여기서는 Context·권한·Intent 실행처럼
 * 모든 도구가 함께 쓰는 동작만 다뤄요. 실패는 빈 성공으로 감추지 않고 해요체 오류로 돌려줘요.
 */
internal class AndroidTools(private val hostProvider: () -> PluginHost?) {
    @Volatile
    private var torchCameraId: String? = null

    @Volatile
    private var torchEnabled: Boolean = false

    internal fun hostOrNull(): PluginHost? = hostProvider()

    internal fun contextOrNull(): Context? = hostProvider()?.androidContext as? Context

    internal fun requireContext(): Context = contextOrNull()
        ?: throw IllegalStateException("Android 호스트에 연결되지 않았어요. Logent Android 앱에서 실행해 주세요.")

    internal fun missingHost(): ToolResult = MISSING_HOST_RESULT

    internal fun isPermissionGranted(permission: String): Boolean =
        contextOrNull()?.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    /**
     * 런타임 권한을 실행 시점에 확인하고, 없으면 호스트 화면에서 요청해요.
     * 실패·거부 시 호스트가 돌려준 이유와 기능별 설정 안내를 오류로 돌려줘요.
     */
    internal suspend fun ensurePermission(permission: String, guidance: String): ToolResult? {
        val host = hostOrNull() ?: return MISSING_HOST_RESULT
        val context = host.androidContext as? Context ?: return MISSING_HOST_RESULT
        return ensurePermissionWith(
            permission = permission,
            guidance = guidance,
            isGranted = { context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED },
            requestPermission = { host.requestAndroidPermission(it) },
        )
    }

    /** WRITE_SETTINGS는 런타임 권한이 아니라 특수 권한이라 설정 화면을 열어 안내해요. */
    internal fun canWriteSystemSettings(context: Context): Boolean = Settings.System.canWrite(context)

    internal fun writeSettingsDenied(context: Context): ToolResult {
        val launchFailure = runCatching {
            start(writeSettingsPlan(context.packageName))
        }.fold(
            onSuccess = { it?.text },
            onFailure = { it.message ?: it.javaClass.simpleName },
        )
        return if (launchFailure == null) {
            ToolResult(
                "시스템 설정 변경 권한이 없어 이 값을 바꿀 수 없어요. " +
                    "시스템 설정 변경 권한 화면을 열었어요. Logent를 허용한 뒤 다시 시도해 주세요. " +
                    "(설정 → 앱 → 특수 권한 → 시스템 설정 변경)",
                isError = true,
            )
        } else {
            ToolResult(
                "시스템 설정 변경 권한이 없어 이 값을 바꿀 수 없고, 권한 화면도 열지 못했어요. ($launchFailure) " +
                    "설정 → 앱 → 특수 권한 → 시스템 설정 변경에서 Logent를 허용해 주세요. " +
                    "(android.settings.action.MANAGE_WRITE_SETTINGS)",
                isError = true,
            )
        }
    }

    /**
     * 계획을 실제 Intent로 만들어 실행해요. 실행에 성공하면 null, 실패하면 오류를 돌려줘요.
     * Application Context에서도 열리도록 NEW_TASK를 붙여요.
     */
    internal fun start(plan: IntentPlan): ToolResult? = startIntent(plan.toIntent(), plan.action)

    internal fun startIntent(intent: Intent, label: String): ToolResult? {
        val context = contextOrNull() ?: return missingHost()
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(intent)
            null
        } catch (error: ActivityNotFoundException) {
            ToolResult(
                "이 기기에서 해당 화면을 열 수 있는 앱을 찾지 못했어요. ($label)",
                isError = true,
            )
        } catch (error: SecurityException) {
            ToolResult(
                "Android 보안 정책이 이 화면 열기를 막았어요. ${error.message ?: label}",
                isError = true,
            )
        }
    }

    internal fun startOrResult(plan: IntentPlan, successMessage: String): ToolResult =
        start(plan) ?: ToolResult(successMessage)

    internal fun rememberedTorchCameraId(): String? = torchCameraId

    internal fun isTorchRememberedOn(): Boolean = torchEnabled

    internal fun rememberTorch(cameraId: String, enabled: Boolean) {
        torchCameraId = cameraId
        torchEnabled = enabled
    }

    internal fun clearTorchCamera() {
        torchCameraId = null
        torchEnabled = false
    }

    /**
     * Android 호출에서 나온 예외를 사용자에게 보여 줄 오류로 바꿔요.
     * 취소 예외는 삼키지 않고 그대로 전파해요.
     */
    internal suspend fun safe(block: suspend () -> ToolResult): ToolResult = withContext(Dispatchers.IO) {
        try {
            block()
        } catch (error: CancellationException) {
            throw error
        } catch (error: SecurityException) {
            ToolResult(
                "Android 보안 정책이 이 동작을 막았어요. 권한·기기 정책을 확인해 주세요. " +
                    (error.message ?: ""),
                isError = true,
            )
        } catch (error: Exception) {
            ToolResult(
                "Android 기능을 실행하지 못했어요. " + (error.message ?: error.javaClass.simpleName),
                isError = true,
            )
        }
    }
}

private val MISSING_HOST_RESULT = ToolResult(
    "Android 호스트에 연결되지 않았어요. Logent Android 앱에서 실행해 주세요.",
    isError = true,
)

/**
 * 런타임 권한 요청 결과를 검사해 의미 있는 실패 이유를 보존해요.
 * Android Context 없이 JVM 단위 테스트로도 흐름을 검증할 수 있게 분리했어요.
 */
internal suspend fun ensurePermissionWith(
    permission: String,
    guidance: String,
    isGranted: () -> Boolean,
    requestPermission: suspend (String) -> Result<Boolean>,
): ToolResult? {
    if (isGranted()) return null
    val outcome = requestPermission(permission)
    outcome.exceptionOrNull()?.let { if (it is CancellationException) throw it }
    if (isGranted()) return null
    val reason = outcome.exceptionOrNull()?.message?.trim()?.takeIf { it.isNotEmpty() }
    val message = if (reason != null) {
        "${permissionLabel(permission)} 권한을 얻지 못했어요. ($reason) $guidance"
    } else {
        "${permissionLabel(permission)} 권한이 필요해요. $guidance"
    }
    return ToolResult(message, isError = true)
}

internal fun toolError(message: String): ToolResult = ToolResult(message, isError = true)

private fun IntentPlan.toIntent(): Intent {
    val intent = Intent(action)
    if (data != null && type != null) {
        intent.setDataAndType(Uri.parse(data), type)
    } else {
        data?.let { intent.data = Uri.parse(it) }
        type?.let { intent.type = it }
    }
    packageName?.let { intent.setPackage(it) }
    categories.forEach { intent.addCategory(it) }
    extras.forEach { extra ->
        when (extra) {
            is IntentExtra.Text -> intent.putExtra(extra.key, extra.value)
            is IntentExtra.Number -> intent.putExtra(extra.key, extra.value)
            is IntentExtra.Bool -> intent.putExtra(extra.key, extra.value)
        }
    }
    return intent
}
