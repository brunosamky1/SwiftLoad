package com.swiftload.app

import android.app.Application
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * PIN lock of the Private vault.
 *  - 4–6 digit PIN (stored only as a salted PBKDF2 hash), optional fingerprint, security question to reset the PIN.
 *  - Locks when the app goes to the background and after 1 minute without touching the screen
 *    (not while a vault video plays or a backup / import is running).
 *  - 5 wrong PINs -> 30 s wait.
 */
object VaultLock {
    const val IDLE_MS = 60_000L
    private const val MAX_TRIES = 5
    private const val LOCKOUT_MS = 30_000L
    private const val ITERATIONS = 20_000

    val QUESTIONS = arrayOf(
        "What was the name of your first pet?",
        "In which town were you born?",
        "What is your mother's first name?",
        "What was the name of your first school?",
        "What is your favourite food?",
    )

    private lateinit var app: Application
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val _unlocked = MutableStateFlow(false)
    val unlocked: StateFlow<Boolean> = _unlocked
    @Volatile private var lastTouch = 0L
    private val busy = mutableSetOf<String>()
    /** True while a system screen we opened (photo picker, share sheet, file chooser) is on top. */
    @Volatile var externalScreenOpen = false
        set(v) { field = v; if (!v) touch() }

    private fun prefs(c: Context) = c.getSharedPreferences("vault", Context.MODE_PRIVATE)

    fun init(app: Application) {
        this.app = app
        Vault.wipeTemp(app) // leftovers of a crash
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStop(owner: LifecycleOwner) {
                // App went to the background (not to a picker / share sheet we opened ourselves)
                if (!externalScreenOpen) lock()
            }
        })
    }

    // ---------------------------------------------------------------- setup

    fun isSetUp(c: Context) = prefs(c).contains("pinHash")
    fun pinLength(c: Context) = prefs(c).getInt("pinLength", 4)
    fun question(c: Context) = prefs(c).getString("question", QUESTIONS[0]) ?: QUESTIONS[0]
    fun biometricEnabled(c: Context) = prefs(c).getBoolean("biometric", false)
    fun setBiometric(c: Context, on: Boolean) = prefs(c).edit().putBoolean("biometric", on).apply()
    fun warningShown(c: Context) = prefs(c).getBoolean("warningShown", false)
    fun setWarningShown(c: Context) = prefs(c).edit().putBoolean("warningShown", true).apply()

    fun isValidPin(pin: String) = pin.length in 4..6 && pin.all { it.isDigit() }

    fun setUp(c: Context, pin: String, questionIndex: Int, answer: String) {
        require(isValidPin(pin))
        val pinSalt = salt(); val ansSalt = salt()
        prefs(c).edit()
            .putString("pinSalt", pinSalt).putString("pinHash", hash(pin, pinSalt)).putInt("pinLength", pin.length)
            .putString("question", QUESTIONS[questionIndex.coerceIn(0, QUESTIONS.lastIndex)])
            .putString("answerSalt", ansSalt).putString("answerHash", hash(normalize(answer), ansSalt))
            .putInt("tries", 0).putLong("lockoutUntil", 0)
            .apply()
    }

    fun changePin(c: Context, pin: String) {
        require(isValidPin(pin))
        val s = salt()
        prefs(c).edit().putString("pinSalt", s).putString("pinHash", hash(pin, s)).putInt("pinLength", pin.length)
            .putInt("tries", 0).putLong("lockoutUntil", 0).apply()
    }

    // ---------------------------------------------------------------- unlocking

    /** Milliseconds to wait before the next try (0 = may try now). */
    fun waitMs(c: Context): Long = (prefs(c).getLong("lockoutUntil", 0) - System.currentTimeMillis()).coerceAtLeast(0)

    sealed class Result {
        object Ok : Result()
        data class Wrong(val triesLeft: Int) : Result()
        data class Wait(val ms: Long) : Result()
    }

    fun tryPin(c: Context, pin: String): Result {
        waitMs(c).let { if (it > 0) return Result.Wait(it) }
        val p = prefs(c)
        if (same(hash(pin, p.getString("pinSalt", "")!!), p.getString("pinHash", null))) {
            p.edit().putInt("tries", 0).apply()
            unlock()
            return Result.Ok
        }
        val tries = p.getInt("tries", 0) + 1
        return if (tries >= MAX_TRIES) {
            p.edit().putInt("tries", 0).putLong("lockoutUntil", System.currentTimeMillis() + LOCKOUT_MS).apply()
            Result.Wait(LOCKOUT_MS)
        } else {
            p.edit().putInt("tries", tries).apply()
            Result.Wrong(MAX_TRIES - tries)
        }
    }

    fun checkAnswer(c: Context, answer: String): Boolean {
        val p = prefs(c)
        return same(hash(normalize(answer), p.getString("answerSalt", "")!!), p.getString("answerHash", null))
    }

    /** After a fingerprint or PIN check. */
    fun unlock() {
        touch()
        _unlocked.value = true
        scheduleIdleCheck()
    }

    fun lock() {
        if (!::app.isInitialized) return
        val was = _unlocked.value
        _unlocked.value = false
        synchronized(busy) { busy.clear() }
        main.removeCallbacks(idleCheck)
        if (was) Vault.forgetSecrets(app) else Vault.wipeTemp(app)
    }

    // ---------------------------------------------------------------- auto-lock after 1 minute

    fun touch() { lastTouch = SystemClock.elapsedRealtime() }

    /** While busy (video playing, backup running …) the idle timer does not lock. */
    fun setBusy(token: String, on: Boolean) {
        synchronized(busy) { if (on) busy += token else busy -= token }
        touch()
    }

    private val idleCheck = object : Runnable {
        override fun run() {
            if (!_unlocked.value) return
            val idle = synchronized(busy) { busy.isEmpty() } && !externalScreenOpen
            if (idle && SystemClock.elapsedRealtime() - lastTouch >= IDLE_MS) lock()
            else main.postDelayed(this, 5_000)
        }
    }

    private fun scheduleIdleCheck() {
        main.removeCallbacks(idleCheck)
        main.postDelayed(idleCheck, 5_000)
    }

    // ---------------------------------------------------------------- hashing

    private fun salt(): String = Base64.encodeToString(ByteArray(16).also { SecureRandom().nextBytes(it) }, Base64.NO_WRAP)

    private fun normalize(answer: String) = answer.trim().lowercase(Locale.ROOT).replace(Regex("\\s+"), " ")

    private fun hash(secret: String, salt: String): String {
        val spec = PBEKeySpec(secret.toCharArray(), salt.toByteArray(), ITERATIONS, 256)
        val bytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        return Base64.encodeToString(bytes, Base64.NO_WRAP)
    }

    private fun same(a: String?, b: String?) = a != null && b != null && MessageDigest.isEqual(a.toByteArray(), b.toByteArray())
}
