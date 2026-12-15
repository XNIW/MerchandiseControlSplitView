package com.example.merchandisecontrolsplitview.data

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.os.Process
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.merchandisecontrolsplitview.ApplicationSupabaseConfiguration
import com.example.merchandisecontrolsplitview.MerchandiseControlApplication
import io.github.jan.supabase.annotations.SupabaseInternal
import io.github.jan.supabase.auth.SettingsSessionManager
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.auth.createDefaultSettingsKey
import io.github.jan.supabase.auth.providers.builtin.Email
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Runs in separate processes with the normal auth owner and persistent preferences, on a local fixture only. */
@RunWith(AndroidJUnit4::class)
class Task146LocalAuthExpiryDeviceTest {
    @OptIn(SupabaseInternal::class)
    @Test
    fun restoreAndInvalidateLocalSession(): Unit = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Requires the owned GoTrue fixture", args.getString("task146LocalAuthExpiry") == "true")
        check(instrumentation is MobileSyncPerformanceTestRunner)
        val target = instrumentation.targetContext
        check(target.applicationContext.javaClass == Application::class.java)
        val runId = args.getString("task146RunId").orEmpty()
        check(Regex("[a-z0-9-]{1,24}").matches(runId))
        val phase = args.getString("task146AuthPhase").orEmpty()
        check(phase in setOf("seed", "refresh", "revoked", "restarted"))
        val secret = File(target.filesDir, "task146-gotrue-$runId.json")
        try {
            val fixture = try {
                AuthFixture(JSONObject(secret.readText()))
            } finally {
                check(!secret.exists() || secret.delete())
            }
            val scope = object : ContextWrapper(target) {
                override fun getApplicationContext(): Context = this
                override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                    target.getSharedPreferences("task146_gotrue_${runId}_$name", mode)
            }
            val preferences = scope.getSharedPreferences("${scope.packageName}_preferences", Context.MODE_PRIVATE)
            val sessionKey = "${createDefaultSettingsKey(fixture.url.split("//").last())}-${SettingsSessionManager.SETTINGS_KEY}"
            val beforeStored = preferences.contains(sessionKey)
            checkProof(beforeStored == (phase == "refresh" || phase == "revoked"), "stored_phase_precondition")
            val app = object : MerchandiseControlApplication() {
                override val supabaseConfiguration = ApplicationSupabaseConfiguration(fixture.url, fixture.publishable)
                fun attach() = attachBaseContext(scope)
            }.apply { attach() }
            val owner = requireNotNull(app.supabaseClient) as GenerationOwnedSupabaseClient
            val manager = app.authManager
            try {
                val result = JSONObject().put("phase", phase).put("pid", Process.myPid()).put("ownerId", fixture.owner)
                if (phase == "seed") {
                    owner.captureClient().auth.signInWith(Email) {
                        email = fixture.email
                        password = fixture.password
                    }
                }
                manager.restoreSession()
                if (phase == "seed" || phase == "refresh") {
                    withTimeout(25_000L) {
                        while ((manager.state.value as? AuthState.SignedIn)?.userId != fixture.owner) delay(100L)
                    }
                    val token = owner.captureClient().auth.currentSessionOrNull()?.accessToken
                        ?: throw ProbeFailure("session_claims_missing")
                    val claims = readClaims(token)
                    val account = claims.getString("sub")
                    val id = UUID.fromString(claims.getString("session_id")).toString()
                    val iat = claims.getLong("iat")
                    val expiry = claims.getLong("exp")
                    checkProof(account == fixture.owner && expiry - iat in 115L..125L, "session_claims_mismatch")
                    if (phase == "refresh") {
                        val previousId = args.getString("task146PriorSessionId").orEmpty()
                        val previousExpiry = args.getString("task146PriorExpiry")?.toLongOrNull() ?: 0L
                        checkProof(id == previousId && previousExpiry > 0L && iat > previousExpiry &&
                            expiry > previousExpiry, "session_did_not_naturally_renew")
                    }
                    checkProof(preferences.contains(sessionKey) && manager.localIdentity.value?.userId == fixture.owner,
                        "signed_in_persistence_missing")
                    result.put("sessionId", id).put("issuedAt", iat).put("expiresAt", expiry)
                        .put("stored", true).put("signedIn", true)
                } else {
                    withTimeout(30_000L) {
                        while (manager.state.value != AuthState.SignedOut || preferences.contains(sessionKey) ||
                            manager.localIdentity.value != null) delay(100L)
                    }
                    checkProof(!preferences.contains(SettingsSessionManager.SETTINGS_KEY) &&
                        owner.captureClientOrNull()?.auth?.currentSessionOrNull() == null, "revoked_session_residual")
                    result.put("signedOut", true).put("stored", false).put("localIdentity", false)
                }
                instrumentation.sendStatus(2, Bundle().apply {
                    putString("task146LocalAuthResult", result.toString())
                })
            } finally {
                manager.shutdown()
                withContext(NonCancellable) {
                    owner.close()
                }
            }
        } catch (failure: ProbeFailure) {
            throw AssertionError("TASK146 GoTrue $phase ${failure.code}")
        } catch (cancelled: CancellationException) {
            throw AssertionError("TASK146 GoTrue $phase ${cancelled::class.java.simpleName}")
        } catch (failure: Throwable) {
            // HTTP and persistence exception bodies can contain authentication material.
            throw AssertionError("TASK146 GoTrue $phase ${failure::class.java.simpleName}")
        }
    }

    private fun readClaims(token: String): JSONObject {
        val parts = token.split('.')
        checkProof(parts.size == 3, "session_jwt_shape")
        return JSONObject(Base64.decode(parts[1], Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
            .toString(Charsets.UTF_8))
    }

    private fun checkProof(condition: Boolean, code: String) {
        if (!condition) throw ProbeFailure(code)
    }

    private class ProbeFailure(val code: String) : IllegalStateException()

    private class AuthFixture(data: JSONObject) {
        val url: String = data.getString("apiUrl")
        val publishable: String = data.getString("publishableKey")
        val email: String = data.getJSONObject("credentials").getString("email")
        val password: String = data.getJSONObject("credentials").getString("password")
        val owner: String = UUID.fromString(data.getJSONObject("fixture").getString("ownerId")).toString()

        init {
            val origin = Uri.parse(url)
            check(url == "http://127.0.0.1:65421" && origin.userInfo == null)
            val parts = publishable.split('.')
            check(publishable.startsWith("sb_publishable_") ||
                (parts.size == 3 && JSONObject(
                    Base64.decode(parts[1], Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP).toString(Charsets.UTF_8)
                ).optString("role") == "anon"))
        }
    }
}
