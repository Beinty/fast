package com.huc.fasttype

import android.content.Context
import android.content.Intent
import android.inputmethodservice.InputMethodService
import android.media.AudioManager
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.util.Log
import android.os.Handler
import android.os.Looper

/**
 * The HUC keyboard. Shortcut expansion happens right here, so it needs no
 * accessibility service and cannot be throttled by the system.
 */
class HucKeyboard : InputMethodService(), KeyboardView.Listener, Voice.Sink {

    private var kv: KeyboardView? = null
    private val ui = Handler(Looper.getMainLooper())

    /** Translate mode: what he is typing into the box, and what we put in the field. */
    private var transOn = false
    private val transBuf = StringBuilder()
    private var transJob: Runnable? = null
    /** Exactly what we last put in the app's field, so it can be replaced cleanly. */
    /** The finished translation, waiting for him to ask for it. */
    private var transReady = ""
    private var transLastSent = ""

    /** Recent pictures shown on the clipboard page, newest first. */
    private var picList: List<Pics.Shot> = emptyList()
    private var picWatcher: android.database.ContentObserver? = null

    /** The last finished word, and how much of it has been rubbed out since. */
    private var lastDone = ""
    private var eraseCount = 0

    /** A word he deleted whole, waiting to see what he types in its place. */
    private var repairFrom: String? = null
    private var repairAt = 0L

    /**
     * Is [good] the same word typed again, or a different word altogether?
     *
     * Only the first means anything: he backspaced over a slip and wrote it properly.
     * Deleting a word and writing something else entirely is just editing, and
     * filing that as a correction would teach the keyboard nonsense.
     */
    private fun looksLikeRepair(bad: String, good: String): Boolean {
        if (bad == good) return false
        if (bad.length < 3 || good.length < 3) return false
        if (Math.abs(bad.length - good.length) > 2) return false
        val left = good.toMutableList()
        var common = 0
        for (c in bad) {
            val i = left.indexOf(c)
            if (i >= 0) { left.removeAt(i); common++ }
        }
        return common >= Math.max(2, Math.min(bad.length, good.length) - 1)
    }

    /** For each letter in [buffer], the keys the finger was between. */
    private val nearBuf = ArrayList<String>(32)

    /**
     * Suggestions are computed after the letter is on screen, never before.
     *
     * Building them means a dictionary search and a repaint, and doing that inside
     * the keypress is what put a gap between the finger and the letter. A few
     * milliseconds' wait also means a burst of fast typing works the dictionary once
     * instead of once per key.
     */
    private val suggJob = Runnable { refreshSugg() }

    /**
     * The correction for the word being typed, worked out before it is asked for.
     *
     * Looking for a repair means a few hundred searches of a two-hundred-thousand
     * word list. Doing that when space is pressed puts all of it between his finger
     * and the screen. Doing it while his hand is still on the way to the space bar
     * puts it nowhere: by the time the key goes down the answer is already sitting
     * there, and all that is left is one delete and one commit.
     */
    private var specWord = ""
    private var specFix: String? = null
    private var specConf = 0f
    private var specDone = false

    /**
     * Where the searching happens.
     *
     * One background thread, not a pool: the work is a queue of guesses about one
     * word, and the only one worth having is the newest. Everything heavy — the
     * repair search and the dictionary scan behind the strip — runs here, and the
     * drawing thread is left to draw.
     */
    private val worker by lazy {
        android.os.HandlerThread("huc-think", android.os.Process.THREAD_PRIORITY_BACKGROUND)
            .also { it.start() }
    }
    private val bg by lazy { Handler(worker.looper) }

    /** Bumped on every keystroke; an answer about an older word is dropped. */
    private var think = 0

    private val specJob = Runnable { speculate() }

    private fun speculate() {
        val w = buffer.toString()
        if (specDone && w == specWord) return
        if (!Store.kbCorrect || w.length < 4) {
            specWord = w; specDone = true; specFix = null; specConf = 0f
            return
        }
        // the touch trail and the words before are read here, on the thread that
        // owns them, and handed over as a snapshot
        val near = ArrayList(nearBuf)
        val p1 = lastWord
        val p2 = prevWord
        val ar = arabic
        val mine = ++think
        bg.post {
            val fix = findFix(w, near, p1, p2, ar)
            val conf = if (fix == null) 0f else lastFixConf
            ui.post {
                if (mine != think) return@post
                specWord = w
                specDone = true
                specFix = fix
                specConf = conf
            }
        }
    }

    /**
     * The one place that decides what a mistyped word should have been.
     *
     * The word before it is part of the question. Two candidates can sit the same
     * distance from what he typed and only one of them is a word he ever writes
     * there, and that is the one he meant.
     */
    /** How sure the last call to [findFix] was, from 0 to 1. */
    @Volatile private var lastFixConf = 0f

    private fun findFix(
        typed: String, near: List<String>, prev: String, prev2: String, ar: Boolean
    ): String? {
        // a repair he taught us himself is not a guess
        val own = UserDict.fixFor(typed, ar)
        if (own != null) { lastFixConf = 1f; return own }
        if (Store.kbLearn && UserDict.isOwn(typed, ar)) { lastFixConf = 0f; return null }
        // A real word is never a mistake. His own words are allowed to pull a
        // misspelling towards them, but not a word that already stands on its own:
        // he writes "بينتي" every day, and that must not turn "بيتي" into it.
        if (Dict.known(typed, ar)) { lastFixConf = 0f; return null }
        UserDict.correct(typed, ar)?.let { lastFixConf = 0.95f; return it }
        // What the sentence says about each candidate. Two things say it: what he
        // himself writes after this word, and the shipped table of what generally
        // follows what. The second was already in the app, half a megabyte of it,
        // and it was only ever consulted to guess the next word — never to settle
        // which of two equally misspelled candidates was meant. Measured, that one
        // omission was the whole of the context score: nought in a hundred before,
        // forty-four in a hundred after.
        val general = Dict.nextAfter(prev2, prev, ar, 6)
        val rate: ((String) -> Float)? =
            if (Store.kbLearn || general.isNotEmpty()) { cand ->
                var w = if (Store.kbLearn) UserDict.contextWeight(prev2, prev, cand, ar)
                else 1f
                if (general.isNotEmpty()) {
                    val k = Dict.fold(cand, ar)
                    var at = -1
                    for (i in general.indices) {
                        if (Dict.fold(general[i], ar) == k) { at = i; break }
                    }
                    if (at in 0..2) w *= 0.45f else if (at >= 0) w *= 0.65f
                }
                w
            } else null
        val out = Dict.correctNear(typed, near, ar, rate)
        lastFixConf = if (out == null) 0f else Dict.lastConfidence
        return out
    }

    /** The straight path, for the moment space is pressed and nothing is ready. */
    private fun findFixNow(typed: String): String? =
        findFix(typed, nearBuf, lastWord, prevWord, arabic)

    private fun scheduleSugg() {
        ui.removeCallbacks(suggJob)
        ui.postDelayed(suggJob, 24)
        ui.removeCallbacks(specJob)
        // later than the strip: while he is still typing there is nothing to guess at,
        // and the moment he pauses is the moment before he reaches for space
        ui.postDelayed(specJob, 110)
    }

    /** Forgets the word being typed, and the touch trail that goes with it. */
    private fun resetWord() {
        buffer.setLength(0)
        nearBuf.clear()
        specDone = false
        specWord = ""
        specFix = null
    }
    private var voice: Voice? = null
    private var voiceBase = ""
    private var voicePartial = 0
    /** True while dictated text is still marked unfinished in the editor. */
    private var composing = false
    /** Words of the current sentence already handed over as ordinary text. */
    private var voiceLocked = ""
    /** Word the auto-correction just replaced, so one backspace puts it back. */
    private var undoTyped: String? = null
    private var undoFixed: String? = null
    private var repeatingDel = false
    /** The last finished word, so the strip can offer what usually follows it. */
    private var lastWord = ""

    /** The word before [lastWord] — two of history is what sharpens a guess. */
    private var prevWord = ""

    /**
     * A repair the engine believes in but not enough to make on its own. It goes
     * to the front of the strip instead of into his sentence.
     */
    private var offered: String? = null
    private var offeredFor = ""
    private var offeredEnd = ""

    /**
     * Below this a correction is offered rather than applied.
     *
     * It was set where it stopped paying: sorting five thousand real repairs by
     * confidence, every step down from 0.95 to 0.75 bought two right repairs for
     * one wrong, and below 0.72 the next repair admitted was likelier to be
     * wrong than right. That reasoning was sound and the answer was still too
     * low to live with — at 0.72 better than one replaced word in four is the
     * wrong word, and a wrong one costs far more than its share of the
     * arithmetic. A repair below the line is not lost; it stands first on the
     * strip, where one tap takes it and fixes it for good.
     *
     * So it is his dial now, and it starts at 0.85.
     */
    private val SURE: Float get() = Store.kbSure / 100f
    private var lastSpaceAt = 0L
    /** For each strip zone: true when it is a new word, false when it completes one. */
    private var suggKinds: List<Boolean> = emptyList()
    private var suggKey = ""

    /**
     * For each suggestion, the text under the cursor it replaces — empty where
     * the ordinary rules apply.
     *
     * A piece of an address is not a word: "." and ":" end the word being typed,
     * so by the time he is at "https:" the keyboard's own buffer is empty and
     * there is nothing for a completion to replace. This carries the span.
     */
    private var suggCut: List<String> = emptyList()

    /**
     * The last run seen under the cursor.
     *
     * A phone number is not ended by a space, it is ended by sending the
     * message — and by then the field is empty and there is nothing left to read
     * back. This is what there was a moment before.
     */
    private var lastRun = ""

    /** How many guesses the scrolling strip may hold. */
    private val MAX_SUGG = 12

    private var arabic = true
    private var shift = 0
    private var page = Pages.LETTERS
    private var lastShiftAt = 0L

    /** Characters typed since the last word break — the shortcut candidate. */
    private val buffer = StringBuilder(32)

    private var pendingShortcut: Shortcut? = null

    override fun onCreate() {
        setTheme(R.style.KbWindow)
        super.onCreate()
        Store.load(this)
        Dict.warm(this)
        UserDict.load(this)
        Clip.load(this)
        watchClipboard()
    }

    private var clipWatcher: android.content.ClipboardManager.OnPrimaryClipChangedListener? = null

    /**
     * Android only lets the app with focus read the clipboard, and the active input
     * method counts while it is on screen — so this catches what is copied during use.
     */
    private fun watchClipboard() {
        try {
            val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                as? android.content.ClipboardManager ?: return
            val l = android.content.ClipboardManager.OnPrimaryClipChangedListener {
                if (Store.kbClip) Clip.capture(this)
                kv?.invalidate()
            }
            cm.addPrimaryClipChangedListener(l)
            clipWatcher = l
        } catch (_: Exception) {
        }
    }

    override fun onCreateInputView(): View {
        val v = KeyboardView(this)
        v.listener = this
        kv = v
        Store.load(this)
        arabic = Store.kbArabicFirst
        v.arabic = arabic
        v.applySettings()
        v.page = page
        v.rebuild()
        v.post { clearWindowBackground() }
        return v
    }

    /**
     * The panel draws its own rounded top corners, so everything behind it has to be
     * see-through — otherwise the corners show the IME window's own background instead
     * of the app, which is what iOS shows there.
     */

    private fun clearWindowBackground() {
        try {
            val w = window?.window
            w?.setBackgroundDrawable(null)
            w?.setDimAmount(0f)
            w?.decorView?.setBackgroundColor(android.graphics.Color.TRANSPARENT)
            w?.findViewById<View>(android.R.id.inputArea)
                ?.setBackgroundColor(android.graphics.Color.TRANSPARENT)
            // belt and braces: every container between the panel and the decor view
            var p = kv?.parent
            var depth = 0
            while (p is View && depth < 12) {
                p.setBackgroundColor(android.graphics.Color.TRANSPARENT)
                p = p.parent
                depth++
            }
            kv?.setBackgroundColor(android.graphics.Color.TRANSPARENT)
        } catch (_: Exception) {
        }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        // day turned into night, or the other way round — repaint in the twin
        kv?.applySettings()
        kv?.rebuild()
    }

    override fun onWindowShown() {
        super.onWindowShown()
        watchGallery()
        syncPics()
        clearWindowBackground()
        Dict.warm(this)
        commitDictated()
        // the moment the keyboard is on screen it may read the clipboard again, so
        // anything copied while it was away is picked up now
        if (Store.kbClip) {
            Clip.capture(this)
            Clip.expire()
        }
    }

    /** Types whatever the system voice screen heard while we were off screen. */
    private fun commitDictated() {
        val text = VoiceResult.take() ?: return
        if (text.isEmpty()) return
        val ic = currentInputConnection ?: run { VoiceResult.pending = text; return }
        ic.beginBatchEdit()
        put(ic, "$text ")
        ic.endBatchEdit()
        resetWord()
        refreshSugg()
    }

    override fun onWindowHidden() {
        super.onWindowHidden()
        voice?.stop()
        kv?.listening = false
        if (transOn) onTransClose()
        // a panel left open would come back over a field it no longer belongs to
        kv?.closeFix()
        UserDict.save()
    }

    override fun onDestroy() {
        try { worker.quitSafely() } catch (_: Throwable) {}
        try { tap.quitSafely() } catch (_: Throwable) {}
        try {
            clipWatcher?.let {
                (getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                    as? android.content.ClipboardManager)
                    ?.removePrimaryClipChangedListener(it)
            }
        } catch (_: Exception) {
        }
        clipWatcher = null
        picWatcher?.let {
            try { contentResolver.unregisterContentObserver(it) } catch (_: Throwable) {}
        }
        picWatcher = null
        Pics.clear()
        voice?.stop()
        voice = null
        Tr.release()
        UserDict.save()
        super.onDestroy()
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        Store.load(this)
        // the keyboard opens all day; if a recording left the sound down, this
        // is the soonest anything of ours can put it back
        Hush.recover(this)
        resetWord()
        lastWord = ""
        prevWord = ""
        offered = null
        pendingShortcut = null
        shift = 0
        autoShifted = false
        capHold = false
        // Chat apps restart the very same field after the first character (to swap
        // the mic for the send arrow, say). Treating that as a new field threw him
        // back to the letters after every digit. The same field keeps its page; a
        // field that only takes numbers opens on the number pad.
        val cls0 = (info?.inputType ?: 0) and android.text.InputType.TYPE_MASK_CLASS
        val numField = cls0 == android.text.InputType.TYPE_CLASS_NUMBER ||
            cls0 == android.text.InputType.TYPE_CLASS_PHONE ||
            cls0 == android.text.InputType.TYPE_CLASS_DATETIME
        val sameField = restarting || (info != null && info.fieldId != 0 &&
            info.fieldId == lastFieldId && info.packageName == lastFieldPkg &&
            System.currentTimeMillis() - lastKeyAt < 3000L)
        val onNumbers = page == Pages.SYM1 || page == Pages.SYM2 || page == Pages.NPAD
        page = when {
            numField -> Pages.NPAD
            sameField && onNumbers -> page
            else -> Pages.LETTERS
        }
        lastFieldId = info?.fieldId ?: 0
        lastFieldPkg = info?.packageName
        // the blue key says what this field actually does
        // a password or a one-time code is the one thing a clipboard history
        // must not keep: it outlives its use by hours and sits in a list
        val secret = isSecretField(info)
        Clip.blocked = secret
        UserDict.blocked = secret
        val act = info?.imeOptions?.and(EditorInfo.IME_MASK_ACTION) ?: EditorInfo.IME_ACTION_NONE
        KbLayout.actionIcon =
            if (act == EditorInfo.IME_ACTION_SEARCH) Ico.SEARCH else Ico.ENTER
        // and the language label gets its moment each time the keyboard opens
        kv?.flashLangLabel()
        if (transOn) {
            transOn = false
            transLastSent = ""
            transBuf.setLength(0)
        }
        kv?.let {
            it.setTranslate(false)
            it.setToolsOpen(false)
            it.applySettings()
            it.shift = 0
            it.page = page
            it.suggText = ""
            it.suggs = emptyList()
            it.rebuild()
        }
        clearWindowBackground()
        commitDictated()
        ui.post(autoCapRun)
    }

    private var lastFieldId = 0
    private var lastFieldPkg: String? = null
    private var lastKeyAt = 0L

    /**
     * English starts a field and a sentence with a capital, by itself.
     *
     * Only a shift this keyboard turned on is ever turned off here; one he pressed
     * himself stays until the letter it was for. Fields for addresses, links and
     * passwords are left alone, since a capital there is wrong.
     */
    private var autoShifted = false
    private var capHold = false
    private val autoCapRun = Runnable { autoCap() }

    private fun autoCap() {
        if (!Store.kbAutoCap || arabic || page != Pages.LETTERS || shift == 2) return
        if (transOn || kv?.clipSearchOn == true) return
        val info = currentInputEditorInfo ?: return
        val t = info.inputType
        if (t and android.text.InputType.TYPE_MASK_CLASS != android.text.InputType.TYPE_CLASS_TEXT) return
        val v = t and android.text.InputType.TYPE_MASK_VARIATION
        if (v == android.text.InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS ||
            v == android.text.InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS ||
            v == android.text.InputType.TYPE_TEXT_VARIATION_URI ||
            v == android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD ||
            v == android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
            v == android.text.InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD ||
            v == android.text.InputType.TYPE_TEXT_VARIATION_FILTER
        ) return
        val ic = currentInputConnection ?: return
        val before = ic.getTextBeforeCursor(3, 0)?.toString() ?: return
        val want = before.isEmpty() || before.endsWith("\n") ||
            Regex("[.!?\u061F]\\s+$").containsMatchIn(before)
        if (capHold) {
            if (!want) capHold = false
            return
        }
        if (want && shift == 0) {
            shift = 1
            autoShifted = true
            kv?.shift = 1
            kv?.relabel()
        } else if (!want && shift == 1 && autoShifted) {
            shift = 0
            autoShifted = false
            kv?.shift = 0
            kv?.relabel()
        }
    }

    /** One step of the space-bar trackpad: the arrow keys, so the app moves it visually. */
    override fun onCursor(dir: Int) {
        val ic = currentInputConnection ?: return
        releaseComposing(ic)
        resetWord()
        sendDownUpKeyEvents(
            if (dir > 0) android.view.KeyEvent.KEYCODE_DPAD_RIGHT
            else android.view.KeyEvent.KEYCODE_DPAD_LEFT
        )
    }

    /**
     * The field went empty under us.
     *
     * Most chat apps clear the box themselves when the send button is tapped, with no
     * key event we could see — so the keyboard went on offering what usually follows
     * the last word he sent, over an empty message box. A cursor sitting at position
     * zero means there is no sentence left to continue.
     */
    override fun onUpdateSelection(
        oldSelStart: Int, oldSelEnd: Int,
        newSelStart: Int, newSelEnd: Int,
        candidatesStart: Int, candidatesEnd: Int
    ) {
        super.onUpdateSelection(
            oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd
        )
        ui.removeCallbacks(autoCapRun)
        ui.post(autoCapRun)
        // While dictation is running the text is marked unfinished and the app
        // moves the cursor about inside it; none of that is him moving it.
        if (transOn || composing) { lostPlace(); return }

        // The field just went empty: he sent it. Whatever was under the cursor a
        // moment ago was finished, and this is the only notice we get.
        if (newSelStart == 0 && newSelEnd == 0 && oldSelStart > 0 &&
            lastRun.isNotEmpty()
        ) {
            if (Store.kbLearn) UserDict.seenToken(lastRun)
            lastRun = ""
        }

        // Only a cursor at the very start of the field used to count as having
        // moved. Every other move was ignored — including the one he actually
        // makes, a tap into the middle of a sentence to go back and fix a word.
        // The keyboard went on believing the cursor was still at the end of the
        // word it had been typing, with that word still in its buffer, and the
        // next correction deleted that many characters from wherever the cursor
        // now was. What it ate was the word in front of the one he meant.
        // Nothing was known about where the cursor was, so this report is the
        // first thing we know. It tells us nothing is stale, only where we are.
        if (expectN == 0) {
            pushExpect(newSelStart)
            if (newSelStart == newSelEnd) return
        }

        val jumped = newSelStart != newSelEnd || !ours(newSelStart)
        if (jumped) {
            lostPlace()
            pushExpect(newSelStart)
            forgetPlace()
            scheduleSugg()
        }
    }

    /**
     * Every place this keyboard has told the field to put the cursor, newest last.
     *
     * One expected position is not enough, and that was my mistake two days ago.
     * The app reports selection changes late and in its own time: type three
     * letters quickly and the three reports can arrive after all three edits are
     * done, each naming a position the keyboard has already moved past. Compared
     * against a single "expected" number, every one of those looks like him
     * tapping somewhere else — so the keyboard threw away the word in hand on
     * almost every keystroke, which is why a shortcut only fired after a couple
     * of backspaces had let it catch up, and why typing went heavy: each false
     * alarm rebuilt the suggestion strip.
     *
     * So the recent few are kept. A report naming any of them is this keyboard's
     * own work arriving late; anything else is a cursor that moved on its own.
     */
    private val expect = IntArray(12)
    private var expectN = 0

    private fun pushExpect(at: Int) {
        if (expectN == expect.size) {
            System.arraycopy(expect, 1, expect, 0, expect.size - 1)
            expectN--
        }
        expect[expectN++] = at
    }

    /** The position the keyboard believes the cursor is at, or -1 if unknown. */
    private val expectSel: Int
        get() = if (expectN == 0) -1 else expect[expectN - 1]

    private fun wrote(delta: Int) {
        val at = expectSel
        if (at >= 0) pushExpect((at + delta).coerceAtLeast(0))
    }

    /** The cursor has moved by an amount we cannot work out — stop guessing. */
    private fun lostPlace() {
        expectN = 0
    }

    /**
     * True when [at] is a place this keyboard put the cursor. Everything older
     * than the match is dropped, so a report can only be used once.
     */
    private fun ours(at: Int): Boolean {
        for (i in 0 until expectN) {
            if (expect[i] == at) {
                val keep = expectN - i
                System.arraycopy(expect, i, expect, 0, keep)
                expectN = keep
                return true
            }
        }
        return false
    }

    /** Writes to the field and keeps the expected cursor in step. */
    private fun put(ic: android.view.inputmethod.InputConnection, text: CharSequence) {
        ic.commitText(text, 1)
        wrote(text.length)
    }

    private fun cut(ic: android.view.inputmethod.InputConnection, n: Int) {
        ic.deleteSurroundingText(n, 0)
        wrote(-n)
    }

    /**
     * Everything the keyboard believes about the word in hand, dropped.
     *
     * The cursor has gone somewhere this keyboard did not put it. What is in the
     * buffer belongs to a place on the screen that is no longer where he is
     * writing, and acting on it is how a repair lands on the wrong word.
     */
    private fun forgetPlace() {
        resetWord()
        lastWord = ""
        prevWord = ""
        offered = null
        lastDone = ""
        eraseCount = 0
        repairFrom = null
        undoTyped = null
        undoFixed = null
    }

    /**
     * Replaces the characters before the cursor, but only if they are still the
     * ones we think they are.
     *
     * Every replacement the keyboard makes — a correction, a shortcut, a tap on
     * the strip — works by deleting a length it remembers and writing over it.
     * That is safe exactly as long as the cursor is where the keyboard left it,
     * and nothing inside the keyboard can be sure of that: another app can move
     * it, and so can a finger. So the text is read back and compared first. One
     * round trip, only at the moment of a replacement, and it leaves the one
     * destructive call in the keyboard unable to aim at the wrong word.
     */
    private fun replace(
        ic: android.view.inputmethod.InputConnection,
        expect: String, with: String
    ): Boolean {
        if (expect.isEmpty()) {
            put(ic, with)
            return true
        }
        val there = ic.getTextBeforeCursor(expect.length, 0)?.toString()
        if (there != expect) return false
        ic.beginBatchEdit()
        ic.deleteSurroundingText(expect.length, 0)
        ic.commitText(with, 1)
        ic.endBatchEdit()
        wrote(with.length - expect.length)
        return true
    }

    override fun onFinishInput() {
        // He pressed send, or left the field. For an address that is the end of
        // it — far more often than a space ever is.
        if (Store.kbLearn) {
            currentInputConnection?.let { learnTokenBeforeCursor(it) }
            if (lastRun.isNotEmpty()) { UserDict.seenToken(lastRun); lastRun = "" }
        }
        if (composing) {
            composing = false
            try {
                currentInputConnection?.finishComposingText()
            } catch (_: Exception) {
            }
        }
        super.onFinishInput()
        resetWord()
        pendingShortcut = null
    }

    // ---------------- listener ----------------

    override fun onChar(raw: String) {
        // A field that only takes numbers — a phone box, a code, an amount — will not
        // understand ٠١٢. The keys keep showing Arabic digits; only what reaches the
        // field changes, and only there.
        val s = if (arabic) westernIfNumberField(raw) else raw
        lastKeyAt = System.currentTimeMillis()

        if (kv?.clipSearchOn == true) {
            kv?.setClipQuery((kv?.clipQuery ?: "") + s)
            return
        }
        if (transOn) {
            transBuf.append(s)
            // a space ends a word, and that is the moment a translation is worth having
            afterTransEdit(s == " " || s == "\n")
            return
        }
        val ic = currentInputConnection ?: return
        undoTyped = null
        undoFixed = null
        releaseComposing(ic)

        // two quick taps on space end the sentence instead of leaving a double gap
        if (s == " " && Store.kbDoubleSpace) {
            val now = System.currentTimeMillis()
            val quick = now - lastSpaceAt < 700L
            lastSpaceAt = now
            if (quick && buffer.isEmpty() && endsWithLetterThenSpace(ic)) {
                ic.beginBatchEdit()
                cut(ic, 1)
                put(ic, ". ")
                ic.endBatchEdit()
                lastSpaceAt = 0L
                lastWord = ""
                prevWord = ""
                offered = null
                feedback()
                scheduleSugg()
                afterType()
                return
            }
        } else if (s != " ") {
            lastSpaceAt = 0L
        }

        // A vowel mark belongs to the letter in front of it, not to the word the
        // corrector is watching: leaving it out of the buffer keeps "كَتب" the word
        // "كتب" as far as spelling is concerned, which is what it is.
        if (s.length == 1 && isMark(s[0])) {
            put(ic, s)
            feedback()
            afterType()
            return
        }

        val isBreak = s.length == 1 && isWordBreak(s[0])

        if (isBreak && Store.kbExpand) {
            // the field, not the buffer: if the word on screen is a trigger it
            // expands, whatever this keyboard thought it had typed
            val hit = matchShortcutIn(ic)
            if (hit != null && replace(ic, hit.trigger, hit.phrase + s)) {
                resetWord()
                feedback()
                scheduleSugg()
                afterType()
                return
            }
        }

        if (isBreak && buffer.isNotEmpty()) {
            val typed = buffer.toString()

            var fixed: String? = null
            if (Store.kbCorrect) {
                // nearly always already known, so this costs nothing at all here
                val ready = specDone && specWord == typed
                val cand = if (ready) specFix else findFixNow(typed)
                val conf = if (ready) specConf else lastFixConf
                // Sure enough to spend his words on, or only sure enough to offer.
                // Below the line the word he typed stands and the guess goes to the
                // strip, where one tap takes it and ignoring it costs nothing.
                if (cand != null && conf >= SURE) fixed = cand
                else if (cand != null) {
                    offered = cand
                    offeredFor = typed
                    offeredEnd = s
                } else offered = null
            }

            // The word that joins his vocabulary is the right one, never the slip.
            // Counting the slip was what poisoned this: typed wrong twice, it became
            // "his own spelling" and the keyboard stopped fixing it for good.
            val learnt = fixed ?: typed
            if (Store.kbLearn) {
                // An address or a number never reaches seen(): it only admits
                // letters. Those are the strings most worth not retyping.
                //
                // Read off the field rather than the buffer, because a dot is a
                // word break here — the buffer has already cut
                // hmzazne@gmail.com into "hmzazne@gmail" and "com", and neither
                // half is worth keeping. Only on a space or a newline, which is
                // where the whole thing has actually ended.
                if (s == " " || s == "\n") learnTokenBeforeCursor(ic)
                // The joins, though, are right even half way through: "https://"
                // is the same join whether or not the address after it is
                // finished, and an address is far more often ended by sending the
                // message than by a space.
                else piecesBeforeCursor(ic)
                // A word we were about to correct and only held back on is not a
                // word of his. Counting it here is how a slip the engine already
                // had an answer for climbed into his vocabulary and put itself
                // beyond correction.
                if (offered == null || fixed != null) UserDict.seen(learnt, arabic)
                if (lastWord.isNotEmpty()) UserDict.seenPair(lastWord, learnt, arabic)
                if (prevWord.isNotEmpty() && lastWord.isNotEmpty()) {
                    UserDict.seenTri(prevWord, lastWord, learnt, arabic)
                }

                // he rubbed out a word a moment ago and has just retyped it — that
                // second attempt is him telling us what the first one should have been
                val rf = repairFrom
                if (rf != null) {
                    repairFrom = null
                    if (System.currentTimeMillis() - repairAt < 25_000L &&
                        looksLikeRepair(rf, learnt)
                    ) {
                        UserDict.learnFix(rf, learnt, arabic)
                    }
                }
            }
            prevWord = lastWord
            lastWord = learnt
            lastDone = learnt
            eraseCount = 0

            if (fixed != null && replace(ic, typed, fixed + s)) {
                offered = null
                undoTyped = typed
                undoFixed = fixed
                // worth remembering straight away; one backspace takes it back out
                // Remembering a repair is part of correcting, not part of
                // learning his vocabulary. Tying it to the vocabulary switch meant
                // that with that switch off nothing was ever remembered and the
                // engine re-decided from scratch every single time.
                UserDict.learnFix(typed, fixed, arabic)
                resetWord()
                feedback()
                scheduleSugg()
                afterType()
                return
            }
        }

        put(ic, s)

        if (isBreak) resetWord()
        else {
            offered = null
            buffer.append(s)
            nearBuf.add(kv?.lastNear ?: "")
            eraseCount = 0
            if (buffer.length > 32) {
                buffer.delete(0, buffer.length - 32)
                while (nearBuf.size > buffer.length) nearBuf.removeAt(0)
            }
            if (Store.kbExpandInstant && Store.kbExpand) {
                val hit = matchShortcutIn(ic)
                if (hit != null && replace(ic, hit.trigger, hit.phrase)) resetWord()
            }
        }

        feedback()
        scheduleSugg()
        afterType()
    }

    /**
     * The run under the cursor, punctuation and all.
     *
     * The buffer holds letters only: a dot or a colon ends a word, so it is
     * emptied the moment he types one. An address is mostly those, and this is
     * what reads it back — "https:" where the buffer has nothing to say.
     */
    private fun tokenBefore(ic: android.view.inputmethod.InputConnection?): String {
        val before = ic?.getTextBeforeCursor(64, 0) ?: return ""
        var i = before.length
        while (i > 0 && !before[i - 1].isWhitespace()) i--
        if (i >= before.length) return ""
        return before.subSequence(i, before.length).toString()
    }

    /** True when the text reads "…letter space", the only case worth replacing. */
    private fun endsWithLetterThenSpace(
        ic: android.view.inputmethod.InputConnection
    ): Boolean {
        val before = ic.getTextBeforeCursor(2, 0) ?: return false
        if (before.length < 2) return false
        return before[1] == ' ' && before[0].isLetterOrDigit()
    }

    private fun afterType() {
        if (shift == 1 && !arabic && page == Pages.LETTERS) {
            shift = 0
            kv?.shift = 0
            kv?.relabel()
        }
    }

    /**
     * The finger landed on one letter and lifted on another, so swap them.
     *
     * Everything the word carries — its letters and the record of which keys the
     * finger was between — has to be swapped with it, or the corrector would be
     * reasoning about a word that is no longer there.
     */
    override fun onReplaceChar(s: String) {
        if (transOn) {
            if (transBuf.isNotEmpty()) transBuf.setLength(transBuf.length - 1)
            transBuf.append(s)
            afterTransEdit(false)
            return
        }
        val ic = currentInputConnection ?: return
        undoTyped = null
        undoFixed = null
        ic.beginBatchEdit()
        cut(ic, 1)
        put(ic, s)
        ic.endBatchEdit()
        if (buffer.isNotEmpty()) {
            buffer.setLength(buffer.length - 1)
            if (nearBuf.isNotEmpty()) nearBuf.removeAt(nearBuf.size - 1)
            buffer.append(s)
            nearBuf.add(kv?.lastNear ?: "")
        }
        scheduleSugg()
    }

    private fun westernIfNumberField(s: String): String {
        if (s.length != 1) return s
        val c = s[0]
        if (c < '\u0660' || c > '\u0669') return s
        val cls = currentInputEditorInfo?.inputType?.and(android.text.InputType.TYPE_MASK_CLASS)
        if (cls != android.text.InputType.TYPE_CLASS_NUMBER &&
            cls != android.text.InputType.TYPE_CLASS_PHONE
        ) return s
        return ('0' + (c.code - 0x0660)).toString()
    }

    override fun onDelete() {
        if (kv?.clipSearchOn == true) {
            val q = kv?.clipQuery ?: ""
            if (q.isEmpty()) onClipSearch() else kv?.setClipQuery(q.dropLast(1))
            return
        }
        if (transOn) {
            if (transBuf.isNotEmpty()) transBuf.setLength(transBuf.length - 1)
            afterTransEdit(false)
            return
        }
        val ic = currentInputConnection ?: return
        releaseComposing(ic)

        // One backspace right after an auto-correction puts the typed word back.
        // It does not end the matter: a backspace lands for all sorts of reasons,
        // so the repair is only dropped. Putting the same word back a second time
        // is what tells us the spelling was meant.
        val t = undoTyped
        val f = undoFixed
        if (t != null && f != null) {
            undoTyped = null
            undoFixed = null
            UserDict.keepAsIs(t, arabic)
            repairFrom = null
            lastDone = t
            eraseCount = 0
            if (!replace(ic, f + " ", t)) {
                // the repaired word is not under the cursor any more, so there is
                // nothing here to undo; a plain backspace is what he asked for
                forgetPlace()
                cut(ic, 1)
                feedback()
                scheduleSugg()
                return
            }
            resetWord()
            buffer.append(t)
            feedback()
            scheduleSugg()
            return
        }

        // getSelectedText is a round trip to the other app, so it only runs on the
        // first press — holding backspace must never pay for it
        if (!repeatingDel) {
            val sel = ic.getSelectedText(0)
            if (sel != null && sel.isNotEmpty()) {
                lastWord = ""
                prevWord = ""
                offered = null
                // a selection is being replaced and its length is the app's
                // business, not ours, so the cursor stops being predictable
                ic.commitText("", 1)
                lostPlace()
                resetWord()
                feedback()
                scheduleSugg()
                return
            }
        }

        cut(ic, 1)
        // Deleting throws away the word the next-word guesses were based on. Leaving
        // them up meant the strip still offered words over an empty message box.
        lastWord = ""
        prevWord = ""
        offered = null
        if (buffer.isNotEmpty()) {
            buffer.setLength(buffer.length - 1)
            if (nearBuf.isNotEmpty()) nearBuf.removeAt(nearBuf.size - 1)
        } else if (lastDone.isNotEmpty()) {
            // past the start of the word being typed, so these presses are eating
            // the word before it — the separator first, then its letters
            eraseCount++
            if (eraseCount >= lastDone.length + 1) {
                repairFrom = lastDone
                repairAt = System.currentTimeMillis()
                lastDone = ""
                eraseCount = 0
            }
        }
        // A held delete fires fifty times a second. Clicking fifty times a second
        // is a rattle, not a click, and rebuilding the strip fifty times for a
        // word that is disappearing is work nobody asked for. Both wait for the
        // finger to come up, where onRepeatState refreshes the strip once.
        if (!repeatingDel) {
            feedback()
            scheduleSugg()
        }
    }

    /** Deletes back to the start of the previous word, for a long backspace hold. */
    /** A tap pastes the last thing copied, with no panel in the way. */
    override fun onClipTap() {
        val pic = Pics.ready
        if (pic != null) {
            feedback()
            val ok = Pics.send(this, currentInputConnection, currentInputEditorInfo, pic)
            if (!ok) {
                kv?.statusOnly = true
                kv?.suggText = "هذا التطبيق ما يستقبل صور من الكيبورد"
                kv?.suggs = listOf("هذا التطبيق ما يستقبل صور من الكيبورد")
                kv?.stripChanged()
                ui.postDelayed({ refreshSugg() }, 1600)
            } else {
                kv?.stripChanged()
            }
            return
        }
        val ic = currentInputConnection ?: return
        Clip.capture(this)
        // anything he queued goes out in the order he queued it, one per tap
        val queued = Clip.queueNext()
        if (queued != null) {
            releaseComposing(ic)
            put(ic, queued)
            feedback()
            if (Clip.queue.isEmpty()) kv?.setClipQueueOff()
            refreshSugg()
            return
        }
        val t = Clip.latest()
        if (t.isNullOrEmpty()) {
            showStrip("الحافظة فارغة")
            ui.postDelayed({ refreshSugg() }, 1100)
            return
        }
        releaseComposing(ic)
        put(ic, t)
        Clip.used()
        resetWord()
        lastWord = ""
        prevWord = ""
        offered = null
        feedback()
        refreshSugg()
    }

    /** A long press opens the list of everything copied lately. */
    override fun onClipHold() {
        Clip.capture(this)
        Clip.expire()
        page = Pages.CLIP
        kv?.page = page
        kv?.rebuild()
        buildShelf()
    }

    override fun onClipPick(index: Int) {
        val t = Clip.all.getOrNull(index)?.text ?: return
        val ic = currentInputConnection
        page = Pages.LETTERS
        kv?.page = page
        kv?.setClipSearch(false)
        kv?.resetClipView()
        kv?.rebuild()
        if (ic != null) {
            releaseComposing(ic)
            put(ic, t)
        }
        Clip.used()
        resetWord()
        lastWord = ""
        prevWord = ""
        offered = null
        feedback()
        refreshSugg()
    }

    override fun onPicPick(index: Int) {
        val shot = picList.getOrNull(index) ?: return
        feedback()
        val ok = Pics.send(this, currentInputConnection, currentInputEditorInfo, shot.uri)
        page = Pages.LETTERS
        kv?.page = Pages.LETTERS
        kv?.rebuild()
        if (!ok) {
            kv?.statusOnly = true
            kv?.suggText = "هذا التطبيق ما يستقبل صور من الكيبورد"
            kv?.suggs = listOf("هذا التطبيق ما يستقبل صور من الكيبورد")
            kv?.stripChanged()
            ui.postDelayed({ refreshSugg() }, 1600)
        }
    }

    private fun watchGallery() {
        if (picWatcher != null || !Store.kbPics || !Pics.allowed(this)) return
        try {
            val obs = object : android.database.ContentObserver(ui) {
                override fun onChange(selfChange: Boolean) {
                    // a screenshot taken while the keyboard is up should appear on the
                    // key without him having to close and open it again
                    ui.postDelayed({ syncPics() }, 350)
                }
            }
            contentResolver.registerContentObserver(
                android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, obs
            )
            picWatcher = obs
        } catch (_: Throwable) {
        }
    }

    /**
     * Re-reads what the gallery has, off the main thread.
     *
     * This used to run where it was called from — which is the moment the keyboard is
     * asked to appear. Asking MediaStore what it holds and then decoding eight
     * screenshots is a third of a second of work, and all of it landed between his
     * tap on the message box and the keyboard showing up. Nothing here is urgent
     * enough to be in front of that.
     */
    private fun syncPics() {
        if (!Store.kbPics || !Pics.allowed(this)) {
            if (Pics.ready != null) { Pics.clear(); kv?.stripChanged() }
            picList = emptyList()
            kv?.picShelf = emptyList()
            return
        }
        val px = (resources.displayMetrics.density * 96f).toInt()
        val app = applicationContext
        Thread {
            val changed = Pics.refresh(app, px) || Pics.fromClipboard(app, px)
            // Only the newest. A row of eight was a gallery, and a gallery is
            // not what the key is for — he wants the thing he just took.
            val list = Pics.recent(app, 1)
            ui.post {
                picList = list
                if (changed) kv?.stripChanged()
            }
        }.apply { isDaemon = true; priority = Thread.MIN_PRIORITY }.start()
    }

    /** Thumbnails cost real time to decode, so they wait until the page is opened. */
    private fun buildShelf() {
        val list = picList
        if (list.isEmpty()) { kv?.picShelf = emptyList(); return }
        val px = (resources.displayMetrics.density * 96f).toInt()
        val app = applicationContext
        Thread {
            val thumbs = list.mapNotNull { Pics.thumb(app, it.uri, px) }
            ui.post {
                kv?.picShelf = thumbs
                if (page == Pages.CLIP) kv?.invalidate()
            }
        }.apply { isDaemon = true; priority = Thread.MIN_PRIORITY }.start()
    }

    override fun onClipClose() {
        page = Pages.LETTERS
        kv?.page = page
        kv?.resetClipView()
        kv?.rebuild()
        refreshSugg()
    }

    /**
     * Search opens with the letters under it, so he can type into it.
     *
     * The clipboard page has no keys of its own; this leaves that page, turns
     * the strip into a search line, and routes what he types there instead of
     * into the field. Tapping it again puts everything back.
     */
    /** Password, PIN and one-time-code fields, by what the app declares them to be. */
    private fun isSecretField(info: EditorInfo?): Boolean {
        val it0 = info?.inputType ?: return false
        val cls = it0 and android.text.InputType.TYPE_MASK_CLASS
        val v = it0 and android.text.InputType.TYPE_MASK_VARIATION
        if (cls == android.text.InputType.TYPE_CLASS_TEXT) {
            if (v == android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                v == android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                v == android.text.InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
            ) return true
        }
        if (cls == android.text.InputType.TYPE_CLASS_NUMBER &&
            v == android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
        ) return true
        return false
    }

    override fun onClipSearch() {
        feedback()
        val on = kv?.clipSearchOn != true
        page = Pages.LETTERS
        kv?.page = page
        kv?.setClipSearch(on)
        kv?.rebuild()
        if (!on) refreshSugg()
    }

    /** One piece out of a clipping — a number, a link — goes in on its own. */
    override fun onClipBit(text: String) {
        feedback()
        val ic = currentInputConnection
        page = Pages.LETTERS
        kv?.page = page
        kv?.resetClipView()
        kv?.rebuild()
        if (ic != null) {
            releaseComposing(ic)
            put(ic, text)
        }
        Clip.used()
        resetWord()
        lastWord = ""
        prevWord = ""
        refreshSugg()
    }

    override fun onDeleteWord() {
        val ic = currentInputConnection ?: return
        undoTyped = null
        undoFixed = null
        val before = ic.getTextBeforeCursor(48, 0) ?: ""
        if (before.isEmpty()) return
        var i = before.length
        while (i > 0 && before[i - 1] == ' ') i--
        while (i > 0 && before[i - 1] != ' ' && before[i - 1] != '\n') i--
        val n = (before.length - i).coerceAtLeast(1)
        cut(ic, n)
        resetWord()
        lastWord = ""
        prevWord = ""
        offered = null
        // through the same 24ms gate the letters use: a held delete fires this
        // many times a second and each one was rebuilding the strip in full
        scheduleSugg()
    }

    override fun onRepeatState(active: Boolean) {
        repeatingDel = active
        if (!active) refreshSugg()
    }

    override fun onEnter() {
        feedback()
        // in translate mode the key means "I'm done" — the translation stays behind
        if (transOn) { onTransClose(); return }
        val ic = currentInputConnection ?: return
        val ei = currentInputEditorInfo
        val action = ei?.imeOptions?.and(EditorInfo.IME_MASK_ACTION) ?: EditorInfo.IME_ACTION_NONE
        val noEnter = (ei?.imeOptions?.and(EditorInfo.IME_FLAG_NO_ENTER_ACTION) ?: 0) != 0

        if (!noEnter && action != EditorInfo.IME_ACTION_NONE &&
            action != EditorInfo.IME_ACTION_UNSPECIFIED
        ) {
            ic.performEditorAction(action)
        } else {
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
        }
        resetWord()
        lastWord = ""
        prevWord = ""
        offered = null
        lastDone = ""
        refreshSugg()
    }

    override fun onShift() {
        feedback()
        val now = System.currentTimeMillis()
        shift = if (now - lastShiftAt < 400) 2 else if (shift > 0) 0 else 1
        lastShiftAt = now
        // he switched off a capital the keyboard gave him: it stays off for this spot
        if (shift == 0 && autoShifted) capHold = true
        autoShifted = false
        kv?.shift = shift
        kv?.relabel()
    }

    override fun onLang() {
        feedback()
        arabic = !arabic
        shift = 0
        resetWord()
        kv?.let {
            it.arabic = arabic
            it.shift = 0
            it.suggText = ""
            it.rebuild()
            it.flashLangLabel()
        }
        autoShifted = false
        ui.post(autoCapRun)
    }

    override fun onPage(p: Int) {
        feedback()
        val v = kv
        page = p
        v?.page = p
        // the faces page shows the tools instead of suggestions, and holds them
        // open, because tapping the same icon again is the way back
        if (p == Pages.EMOJI) v?.setToolsOpen(true)
        else if (v?.toolsAreOpen() == true) v.setToolsOpen(false)
        v?.rebuild()
        if (p == Pages.LETTERS) ui.post(autoCapRun)
    }

    override fun onSuggestionTap() {
        val hit = pendingShortcut ?: return
        val ic = currentInputConnection ?: return
        if (!replace(ic, hit.trigger, hit.phrase)) forgetPlace()
        resetWord()
        refreshSugg()
    }

    override fun onPredictionTap(index: Int) {
        val v = kv ?: return
        if (v.statusOnly) return
        if (pendingShortcut != null) { onSuggestionTap(); return }
        val word = v.suggs.getOrNull(index) ?: return
        if (word.isEmpty()) return
        val ic = currentInputConnection ?: return

        // the offered repair sits at the front and replaces a word already written,
        // along with whatever ended it
        val off = offered
        if (off != null && index == 0 && word == off && buffer.isEmpty()) {
            if (!replace(ic, offeredFor + offeredEnd, off + offeredEnd)) {
                offered = null
                forgetPlace()
                refreshSugg()
                return
            }
            if (Store.kbLearn) {
                UserDict.learnFix(offeredFor, off, arabic)
                UserDict.seen(off, arabic)
            }
            lastWord = off
            lastDone = off
            offered = null
            resetWord()
            undoTyped = null
            undoFixed = null
            feedback()
            refreshSugg()
            return
        }

        val whole = suggKinds.getOrNull(index) ?: false
        val half = buffer.toString()
        // Half an address is still being written: a space after "https://" would
        // put one in the middle of the thing he is in the middle of typing.
        val end = if (word.isNotEmpty() && !word.last().isLetterOrDigit()) "" else " "
        // A piece of an address says for itself what it stands in place of: the
        // dot or the colon ended the word, so the buffer no longer knows.
        val cut = suggCut.getOrNull(index) ?: ""
        if (cut.isNotEmpty()) {
            if (!replace(ic, cut, "$word$end")) { forgetPlace(); refreshSugg(); return }
        } else if (!whole && half.isNotEmpty()) {
            // a completion replaces what is half typed — and only if that really
            // is what sits under the cursor
            if (!replace(ic, half, "$word$end")) { forgetPlace(); refreshSugg(); return }
        } else {
            ic.beginBatchEdit()
            if (whole && half.isNotEmpty()) put(ic, " ")
            put(ic, "$word$end")
            ic.endBatchEdit()
        }
        if (Store.kbLearn && end.isNotEmpty()) {
            UserDict.seen(word, arabic)
            val prev = if (whole && buffer.isNotEmpty()) buffer.toString() else lastWord
            if (prev.isNotEmpty()) UserDict.seenPair(prev, word, arabic)
        }
        // a whole line leaves its last word behind as the context for the next one
        lastWord = if (word.indexOf(' ') >= 0) word.substringAfterLast(' ') else word
        resetWord()
        // He is mid-address, so the next letters belong to the same run: leaving
        // them to the buffer alone would lose everything before the colon.
        if (end.isEmpty()) lastWord = ""
        undoTyped = null
        undoFixed = null
        feedback()
        refreshSugg()
    }

    // ---------------- voice typing ----------------

    // ---- the strip's icon bar, and translation -----------------------------

    override fun onTool(which: Int) {
        feedback()
        when (which) {
            // the faces page is a toggle: the same icon takes him there and back
            0 -> onPage(if (page == Pages.EMOJI) Pages.LETTERS else Pages.EMOJI)
            1 -> onMic()
            2 -> openTranslate()
            3 -> openFix()
            4 -> onClipTap()
            5 -> {
                try {
                    val i = Intent(this, MainActivity::class.java)
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(i)
                } catch (_: Throwable) {
                }
            }
        }
    }

    // ---------------- rewrite ----------------

    /** What the rewrite is working on, so applying it replaces exactly that. */
    private var fixText = ""

    /** True when the selection was used; otherwise the whole field is replaced. */
    private var fixWasSelection = false

    private val FIX_AR = listOf("تصحيح", "فصحى", "رسمي", "تبسيط")
    private val FIX_EN = listOf("Fix", "Formal", "Casual", "Shorter")

    /**
     * The message he copied, when the reply choice is on offer.
     *
     * A keyboard sees only the field it is typing into, so the other person's
     * message cannot be read — it has to be copied over. Empty when there is
     * nothing copied worth replying to, and the choice is then not offered at
     * all rather than offered and failing.
     */
    private var fixReplyTo = ""

    /**
     * Opens the rewrite panel on whatever he has selected, or on the whole field.
     *
     * The selection comes first because it is the explicit instruction; without
     * one the field is the obvious subject. Either way the panel shows what it
     * has taken before anything is sent.
     */
    private fun openFix() {
        val ic = currentInputConnection ?: return
        var text = ""
        fixWasSelection = false
        try {
            val sel = ic.getSelectedText(0)?.toString() ?: ""
            if (sel.isNotBlank()) { text = sel; fixWasSelection = true }
            else {
                val before = ic.getTextBeforeCursor(2000, 0)?.toString() ?: ""
                val after = ic.getTextAfterCursor(2000, 0)?.toString() ?: ""
                text = before + after
            }
        } catch (_: Throwable) {
        }
        text = text.trim()
        // An empty field is the normal state when the point is to reply to
        // something copied, so it is openFixPanel that decides whether there is
        // anything to offer — not this.
        fixText = if (text.length < 3) "" else text
        openFixPanel()
    }

    private fun openFixPanel() {
        fixReplyTo = clipForReply()
        val base = if (fixText.isEmpty()) emptyList()
        else if (looksArabic(fixText)) FIX_AR else FIX_EN
        val opts = if (fixReplyTo.isEmpty()) base else listOf(REPLY_LABEL) + base
        if (opts.isEmpty()) {
            showStrip("اكتب شي أو انسخ رسالة")
            return
        }
        kv?.openFix(
            if (fixText.isNotEmpty()) fixText else shortFor(fixReplyTo),
            opts
        )
    }

    private val REPLY_LABEL = "رد"

    /** What is on the clipboard, if it is worth replying to. */
    private fun clipForReply(): String {
        val t = Clip.latest()?.trim().orEmpty()
        // one word is a password or a code, not a message
        if (t.length < 8 || !t.contains(' ')) return ""
        return t.take(1200)
    }

    private fun shortFor(t: String): String = "رد على: " + t

    private fun looksArabic(t: String): Boolean {
        var ar = 0
        var la = 0
        for (c in t) {
            if (c in '\u0600'..'\u06FF') ar++
            else if (c in 'a'..'z' || c in 'A'..'Z') la++
        }
        return ar >= la
    }

    override fun onFixPick(index: Int) {
        feedback()
        val opts = kv?.fixOpts ?: return
        if (index !in opts.indices) return
        val replyFirst = fixReplyTo.isNotEmpty()

        if (replyFirst && index == 0) {
            kv?.setFixBusy(index)
            val arabic = looksArabic(fixReplyTo)
            Ai.ask(replyPrompt(arabic), listOf(Ai.Turn(false, fixReplyTo)), false) { r ->
                ui.post {
                    if (kv?.fixOn != true) return@post
                    val lines = splitReplies(r.text ?: "")
                    if (lines.isEmpty()) kv?.setFixReplies(emptyList(), r.error ?: "ما طلعت ردود")
                    else kv?.setFixReplies(lines, "")
                }
            }
            return
        }

        val shift = if (replyFirst) 1 else 0
        val arabic = looksArabic(fixText)
        kv?.setFixBusy(index)
        val system = fixPrompt(index - shift, arabic)
        Ai.ask(system, listOf(Ai.Turn(false, fixText)), false) { r ->
            ui.post {
                if (kv?.fixOn != true) return@post
                val out = r.text?.let { cleanFix(it) }
                if (out.isNullOrBlank()) kv?.setFixResult("", r.error ?: "ما طلع رد")
                else kv?.setFixResult(out, "")
            }
        }
    }

    /**
     * Three replies that differ in what they commit to, not in wording.
     *
     * Asking for three phrasings of the same answer gives him nothing to
     * choose between, so the prompt names the three stances: take it on, put
     * it off, ask back.
     */
    private fun replyPrompt(arabic: Boolean): String =
        if (arabic)
            "جاك النص التالي برسالة. اكتب ثلاث ردود مختلفة يگدر يرسلها صاحب الهاتف.\n" +
                "الردود تختلف بالموقف مو بالصياغة: الأول موافقة أو تنفيذ، " +
                "الثاني تأجيل أو اعتذار، الثالث سؤال توضيحي.\n" +
                "كل رد سطر واحد قصير، بعربية سليمة مرتبة بدون أخطاء إملائية، " +
                "ومهذّب وطبيعي مو متكلّف.\n" +
                "رجّع ثلاثة أسطر فقط، كل رد بسطر، بدون ترقيم وبدون شرح وبدون علامات اقتباس. " +
                "لا تستعمل الفاصلة المنقوطة (؛)."
        else
            "The following arrived as a message. Write three different replies the " +
                "phone's owner could send.\nThey must differ in stance, not wording: " +
                "first agree or commit, second defer or decline, third ask a " +
                "clarifying question.\nEach reply is one short line in the same " +
                "register as the message.\nReturn exactly three lines, one reply per " +
                "line, with no numbering, no explanation and no quotes. Never use a " +
                "semicolon."

    /** Takes the model's three lines apart, forgiving the numbering it adds anyway. */
    private fun splitReplies(raw: String): List<String> =
        raw.lineSequence()
            .map { it.trim().removePrefix("-").removePrefix("•").trim() }
            .map { it.replace(Regex("^[0-9\u0660-\u0669]+[.)\u061B:-]\\s*"), "") }
            .map { cleanFix(it) }
            .filter { it.length in 2..300 }
            .take(3)
            .toList()

    /**
     * What the model is told.
     *
     * Every one of these ends the same way: give back the text and nothing else.
     * A model asked to improve writing likes to explain what it improved, and
     * that explanation would go straight into his message.
     */
    private fun fixPrompt(index: Int, arabic: Boolean): String {
        val tail = if (arabic)
            "\n\nرجّع النص المعدّل فقط. بدون شرح وبدون مقدمة وبدون علامات اقتباس. " +
                "لا تستعمل الفاصلة المنقوطة (؛) نهائياً."
        else
            "\n\nReturn only the rewritten text. No explanation, no preface, no quotes. " +
                "Never use a semicolon."
        val body = if (arabic) when (index) {
            0 -> "صحّح الإملاء والهمزات والتاء المربوطة وعلامات الترقيم بهذا النص. " +
                "خلّي اللهجة والأسلوب مثل ما هي بالضبط — لا تحوّلها لفصحى ولا تغيّر الكلمات " +
                "إلا الغلط منها."
            1 -> "أعد كتابة النص بعربية فصحى سليمة وواضحة. حافظ على المعنى كامل " +
                "ولا تضيف معلومة مو موجودة."
            2 -> "أعد كتابة النص بصيغة مخاطبة رسمية مناسبة لجهة حكومية أو إدارية. " +
                "استعمل الصيغ المتعارف عليها وحافظ على المعنى كامل ولا تخترع تفاصيل."
            else -> "اختصر النص وخلّيه أوضح وأبسط، بنفس لغته وأسلوبه، " +
                "بدون ما تحذف أي معلومة مهمة."
        } else when (index) {
            0 -> "Fix the spelling, grammar and punctuation in this text. Keep the " +
                "wording and tone exactly as they are; change only what is wrong."
            1 -> "Rewrite this text in clear formal English. Keep the full meaning " +
                "and add nothing that is not there."
            2 -> "Rewrite this text in a relaxed, friendly tone. Keep the full meaning."
            else -> "Make this text shorter and clearer in the same tone, without " +
                "dropping anything important."
        }
        return body + tail
    }

    /**
     * Strips what a model adds around an answer.
     *
     * The semicolon goes because he reads it as a comma dropped into the middle
     * of a sentence; the prompt asks for none and this makes sure.
     */
    private fun cleanFix(s: String): String {
        var t = s.trim()
        if (t.length > 1 && t.first() == '"' && t.last() == '"') t = t.substring(1, t.length - 1)
        if (t.length > 1 && t.first() == '«' && t.last() == '»') t = t.substring(1, t.length - 1)
        t = t.replace("؛ ", " ").replace("؛", " ")
        t = t.replace("; ", " ").replace(";", " ")
        t = t.replace(Regex("[ \\t]{2,}"), " ")
        return t.trim()
    }

    override fun onFixApply() {
        val out = kv?.fixResult ?: ""
        if (out.isBlank()) return
        feedback()
        val ic = currentInputConnection
        kv?.closeFix()
        if (ic == null) return
        try {
            ic.beginBatchEdit()
            if (fixWasSelection) {
                ic.commitText(out, 1)
            } else {
                // clear the field by its real length, read back rather than assumed
                val before = ic.getTextBeforeCursor(4000, 0)?.toString() ?: ""
                val after = ic.getTextAfterCursor(4000, 0)?.toString() ?: ""
                if (after.isNotEmpty()) ic.deleteSurroundingText(0, after.length)
                if (before.isNotEmpty()) ic.deleteSurroundingText(before.length, 0)
                ic.commitText(out, 1)
            }
            lostPlace()
            ic.endBatchEdit()
        } catch (_: Throwable) {
        }
        resetWord()
        lastWord = ""
        prevWord = ""
        refreshSugg()
    }

    /** A reply was chosen: it goes in as new text, never over what he wrote. */
    override fun onFixReply(index: Int) {
        val list = kv?.fixReplies ?: return
        val out = list.getOrNull(index) ?: return
        feedback()
        val ic = currentInputConnection
        kv?.closeFix()
        try { ic?.commitText(out, 1) } catch (_: Throwable) {}
        resetWord()
        lastWord = ""
        prevWord = ""
        refreshSugg()
    }

    override fun onFixClose() {
        feedback()
        kv?.closeFix()
        refreshSugg()
    }

    private fun openTranslate() {
        val ic = currentInputConnection
        if (ic != null) releaseComposing(ic)
        transOn = true
        transLastSent = ""
        transBuf.setLength(0)
        kv?.setTranslate(true)
        kv?.setTransText("", "")
        // fetch the language pack now rather than on the first letter he types
        Tr.warm(Store.kbTrSrc, Store.kbTrDst)
    }

    override fun onTransClose() {
        transOn = false
        transReady = ""
        transLastSent = ""
        transBuf.setLength(0)
        transJob?.let { ui.removeCallbacks(it) }
        transJob = null
        kv?.setTranslate(false)
        refreshSugg()
    }

    override fun onTransSwap() {
        val src = Store.kbTrSrc
        val dst = Store.kbTrDst
        Store.setTrLang(this, false, dst)
        Store.setTrLang(this, true, if (src == Tr.AUTO) "ar" else src)
        kv?.invalidate()
        transLastSent = ""
        afterTransEdit(true)
    }

    /**
     * The translation is already in the message — it has been going in as he
     * typed — so the action's job is to leave it there and get out of the way.
     */
    /**
     * Puts the translation into the message, and only now.
     *
     * Nothing has been written while he typed, so this is the single moment the
     * chat field changes: the finished line goes in and the bar closes. Pressing
     * it with nothing ready does nothing rather than committing a half sentence.
     */
    override fun onTransGo() {
        if (transReady.isEmpty()) return
        feedback()
        currentInputConnection?.commitText(transReady, 1)
        transOn = false
        transReady = ""
        transLastSent = ""
        transBuf.setLength(0)
        transJob?.let { ui.removeCallbacks(it) }
        transJob = null
        kv?.setTranslate(false)
        refreshSugg()
    }

    /**
     * Brings a copied passage into the translate line.
     *
     * Typing a paragraph letter by letter to translate it is not a thing anyone
     * does, so the line takes what is on the clipboard instead. It replaces
     * rather than appends: he is bringing a passage over, not adding to one.
     */
    override fun onTransPaste() {
        val text = Clip.latest()?.trim().orEmpty()
        if (text.isEmpty()) {
            showStrip("ماكو شي منسوخ")
            return
        }
        feedback()
        transBuf.setLength(0)
        transBuf.append(text)
        transLastSent = ""
        afterTransEdit(true)
    }

    override fun onTransClear() {
        if (transBuf.isEmpty()) return
        feedback()
        transBuf.setLength(0)
        transReady = ""
        transLastSent = ""
        kv?.setTransText("", "")
        kv?.setTransOut("")
        transJob?.let { ui.removeCallbacks(it) }
        transJob = null
    }

    override fun onTransLang(dst: Boolean) {
        feedback()
        kv?.openLangs(dst)
    }

    override fun onLangPick(code: String) {
        feedback()
        page = Pages.LETTERS
        kv?.page = Pages.LETTERS
        kv?.rebuild()
        if (code.isNotEmpty()) {
            transLastSent = ""
            afterTransEdit(true)
        }
    }

    /** Redraws the box and queues a translation; a finished word jumps the queue. */
    private fun afterTransEdit(now: Boolean) {
        feedback()
        kv?.setTransText(transBuf.toString(), Tr.status)
        // what is ready is about to be out of date, so stop calling it ready
        transReady = ""
        kv?.setTransOut("")
        transJob?.let { ui.removeCallbacks(it) }
        val job = Runnable { runTranslate() }
        transJob = job
        ui.postDelayed(job, if (now) 0L else 260L)
    }

    private fun runTranslate() {
        val text = transBuf.toString().trim()
        if (text.isEmpty()) {
            transReady = ""
            transLastSent = ""
            kv?.setTransText(transBuf.toString(), "")
            kv?.setTransOut("")
            return
        }
        // nothing changed since the last request, so there is nothing to ask for
        if (text == transLastSent) return
        transLastSent = text
        Tr.translate(text, Store.kbTrSrc, Store.kbTrDst) { out ->
            if (transOn) {
                // Held, not written. Writing it as he typed meant the chat field
                // filled with half-translated fragments of a sentence he had not
                // finished; the message is left alone until he asks for it.
                transReady = out ?: ""
                kv?.setTransText(transBuf.toString(), Tr.status)
                kv?.setTransOut(transReady)
            }
        }
        kv?.setTransText(transBuf.toString(), Tr.status)
    }

    /**
     * Swaps what we wrote last time for [out].
     *
     * Composing text looked like the tidy way to do this, but apps are free to reset
     * the composing region whenever they like, and when one did, the next update
     * landed on top of his own words instead of ours — which is why text kept
     * disappearing. Reading back what is actually there before deleting it means we
     * only ever remove our own output.
     */
    override fun onMic() {
        Log.i(Voice.TAG, "mic key pressed")
        val vo = voice ?: Voice(this).also { it.sink = this; voice = it }

        if (vo.isListening) {
            vo.stop()
            kv?.listening = false
            kv?.level = 0f
            showStrip("وقّفت")
            ui.postDelayed({ refreshSugg() }, 900)
            return
        }

        if (!vo.hasPermission()) {
            Log.w(Voice.TAG, "RECORD_AUDIO not granted")
            showStrip("وافق على صلاحية المايك وارجع دوس")
            vo.askPermission()
            return
        }
        // no background service on this phone — use the system's voice screen,
        // which the Google app answers even where it registers no service
        if (!vo.hasRealEngine()) {
            if (vo.screenAvailable()) {
                showStrip("فتحت شاشة الصوت…")
                vo.openScreen(arabic)
            } else {
                showStrip("محتاج تطبيق Google — افتح إعدادات الكيبورد")
            }
            return
        }

        // say something the instant the key is pressed, so a slow or failing
        // engine never looks like a dead button
        showStrip("جاري تشغيل المايك…")
        voiceBase = ""
        voicePartial = 0
        composing = false
        voiceLocked = ""
        kv?.listening = true
        vo.start(arabic)
    }

    /**
     * Live text while the sentence is still being spoken.
     *
     * The recogniser re-reads the whole utterance on every update, and its new guess
     * can be *shorter* than the last one — it takes words back. So only the word
     * still being spoken is left open to change: everything up to the last space is
     * handed to the editor as ordinary text the moment it is complete, and from then
     * on nothing can take it away.
     */
    override fun onPartial(text: String) {
        ui.post {
            val ic = currentInputConnection ?: return@post
            lockWords(ic, text)
            showStrip(text)
        }
    }

    private fun lockWords(ic: android.view.inputmethod.InputConnection, text: String) {
        if (text.isEmpty()) return

        // the new guess is shorter than what is already written: the engine dropped
        // words it had given us. Those stay — only the open tail goes.
        if (voiceLocked.isNotEmpty() && voiceLocked.trimEnd().startsWith(text)) {
            if (composing) {
                ic.setComposingText("", 1)
                ic.finishComposingText()
                composing = false
            }
            return
        }

        // the engine contradicted what is already written — append rather than fight
        if (!text.startsWith(voiceLocked)) {
            ic.beginBatchEdit()
            if (composing) ic.finishComposingText()
            if (voiceLocked.isNotEmpty()) ic.commitText(" ", 1)
            lostPlace()
            voiceLocked = ""
            ic.setComposingText(text, 1)
            ic.endBatchEdit()
            composing = true
            return
        }

        val rest = text.substring(voiceLocked.length)
        val cut = rest.lastIndexOf(' ')
        ic.beginBatchEdit()
        if (cut >= 0) {
            // finished words become real text and are safe from here on
            ic.setComposingText(rest.substring(0, cut + 1), 1)
            ic.finishComposingText()
            voiceLocked = text.substring(0, voiceLocked.length + cut + 1)
            val tail = rest.substring(cut + 1)
            if (tail.isNotEmpty()) ic.setComposingText(tail, 1)
            composing = tail.isNotEmpty()
        } else {
            ic.setComposingText(rest, 1)
            composing = true
        }
        ic.endBatchEdit()
    }

    /** A finished sentence. The session stays open for the next one. */
    override fun onSegment(text: String) {
        ui.post {
            val ic = currentInputConnection ?: return@post
            if (text.isNotEmpty()) lockWords(ic, text)
            settleVoice(ic)
        }
    }

    /** Keeps the live text as written, so the next sentence starts after it. */
    override fun onSegmentEnd() {
        ui.post { currentInputConnection?.let { settleVoice(it) } }
    }

    /** Hands dictated text over to the editor before a key touches it. */
    private fun releaseComposing(ic: android.view.inputmethod.InputConnection) {
        voiceLocked = ""
        if (!composing) return
        composing = false
        try {
            ic.finishComposingText()
        } catch (_: Exception) {
        }
    }

    /** Closes off the sentence: nothing of it stays open to change. */
    private fun settleVoice(ic: android.view.inputmethod.InputConnection) {
        if (!composing && voiceLocked.isEmpty()) return
        ic.beginBatchEdit()
        if (composing) ic.finishComposingText()
        ic.commitText(" ", 1)
        lostPlace()
        ic.endBatchEdit()
        composing = false
        voiceLocked = ""
        resetWord()
    }

    override fun onFinal() {
        ui.post {
            currentInputConnection?.let { settleVoice(it) }
            voicePartial = 0
            resetWord()
            kv?.listening = false
            kv?.level = 0f
        }
        // let the "stopped" line sit for a moment before the strip goes back
        ui.postDelayed({ if (voice?.isListening != true) refreshSugg() }, 900)
    }

    override fun onLevel(rms: Float) {
        kv?.level = rms
    }

    override fun onState(listening: Boolean, message: String) {
        // our own voice typing is a recording too, and silencing the phone for it
        // would be silencing it for nothing
        Hush.ours = listening
        ui.post {
            kv?.listening = listening
            if (message.isNotEmpty()) showStrip(message)
            if (!listening) {
                voicePartial = 0
                kv?.level = 0f
                ui.postDelayed({ if (voice?.isListening != true) refreshSugg() }, 1600)
            }
        }
    }

    /** Puts a message across the strip. Not a suggestion — it cannot be tapped. */
    private fun showStrip(text: String) {
        val v = kv ?: return
        suggKey = ""
        v.statusOnly = true
        v.suggText = text
        v.suggs = listOf("", text, "")
        v.invalidate()
    }

    // ---------------- shortcuts ----------------

    /**
     * The shortcut he has just finished typing, if the word he typed is one.
     *
     * The word has to BE the trigger, not end with it. The old rule accepted any
     * trigger sitting at the end of the word as long as the character in front of
     * it was not a letter — which sounds like the same thing and is not, because
     * the only text it ever looked at was the word being typed. A trigger that
     * happened to be the tail of a longer word matched, and the expansion was
     * glued onto what he had written: "اكلك" and a phone number, run together.
     *
     * One word, nothing else on it, then space. That is the whole rule, and it
     * is the rule he described wanting back.
     */
    /**
     * The word sitting before the cursor, read off the field rather than
     * remembered.
     *
     * The buffer is this keyboard's note of what it has typed, and a note can be
     * wrong: the cursor moves, the app rewrites the box, the keyboard opens in
     * the middle of a line. When it is wrong the word on screen and the word in
     * the buffer disagree, and everything keyed off the buffer quietly stops —
     * which is why "ان" showed its shortcut on one try and nothing on the next
     * with identical text on screen. The field is the truth. One read of a few
     * characters is nothing next to getting this wrong.
     */
    private fun wordBefore(ic: android.view.inputmethod.InputConnection): String {
        val before = ic.getTextBeforeCursor(40, 0) ?: return ""
        var i = before.length
        while (i > 0 && !isWordBreak(before[i - 1])) i--
        return before.substring(i)
    }

    /**
     * The shortcut he has just finished typing, if the word he typed is one.
     *
     * The word has to BE the trigger, not end with it: one word, nothing else on
     * it, then space.
     */
    private fun matchFor(word: String): Shortcut? {
        if (word.isEmpty()) return null
        val cands = Store.byLast[word[word.length - 1]] ?: return null
        for (s in cands) if (word == s.trigger) return s
        return null
    }

    /**
     * The shortcut for the word that is really on screen.
     *
     * The buffer is not consulted at all any more, and that is the whole of this
     * fix. It used to be tried first and trusted when it matched, so a stale
     * fragment left in it could name a trigger that the word on screen was not:
     * with "رحرق" written and "رق" left over in the buffer, the keyboard offered
     * the shortcut and, on space, took it. The read-back that is supposed to
     * stop exactly that could not — it checks the two characters the trigger is
     * long, and the last two characters of "رحرق" are "رق". It was asking
     * whether the trigger is there, when the question is whether the word IS the
     * trigger.
     *
     * So the word is read off the field and must equal the trigger entire. One
     * read of forty characters, against a feature that otherwise eats his words.
     */
    private fun matchShortcutIn(ic: android.view.inputmethod.InputConnection?): Shortcut? {
        if (ic == null) return null
        return matchFor(wordBefore(ic))
    }


    /**
     * The strip, rebuilt.
     *
     * Only the cheap half runs here. Working out what to offer means searching a
     * 215,000 word dictionary and two memory-mapped tables of a hundred thousand
     * phrases, and on a one-letter prefix that is a long walk — which was being
     * taken on the typing thread, between his finger landing and the letter
     * appearing. It happens on the worker thread now and lands when it lands;
     * the only thing that waits for it is the strip, which has nothing to say
     * until it is done anyway.
     */
    private fun refreshSugg() {
        val v = kv ?: return
        if (voice?.isListening == true) return
        v.statusOnly = false

        val hit = if (Store.kbExpand) matchShortcutIn(currentInputConnection) else null
        pendingShortcut = hit

        // a matching shortcut owns the whole strip — it is the stronger signal
        if (hit != null) {
            suggKey = ""

            val t = "${hit.trigger}  \u2190  ${hit.phrase}"
            if (t != v.suggText) {
                v.suggText = t
                v.suggNew = listOf(false, false)
                v.suggs = listOf(hit.phrase, "\u201C${hit.trigger}\u201D")
                v.stripChanged()
            }
            return
        }

        val word = buffer.toString()
        val tok = tokenBefore(currentInputConnection)
        // The number page has its own subject, and words are not it
        val nums = v.page == Pages.SYM1 || v.page == Pages.SYM2 || v.page == Pages.NPAD
        if (tok.isNotEmpty()) lastRun = tok

        // the strip is asked to refresh far more often than its answer changes,
        // so an identical question is answered from the last result
        val key = word + "\u0001" + lastWord + "\u0001" + prevWord +
            "\u0001" + tok + "\u0001" + (offered ?: "") +
            (if (nums) "|#" else "") + if (arabic) "|ar" else "|en"
        if (key == suggKey) return
        suggKey = key

        // everything the answer depends on, taken now: by the time the worker
        // runs he may well have typed another letter
        val lastW = lastWord
        val prevW = prevWord
        val off = offered
        val ar = arabic
        bg.post {
            val out = buildSuggs(word, tok, nums, lastW, prevW, off, ar)
            ui.post {
                // he has typed on since; that answer is for a word he has left
                if (suggKey != key) return@post
                val view = kv ?: return@post
                suggKinds = out.second
                suggCut = out.third
                if (view.suggText.isNotEmpty() || view.suggs != out.first) {
                    view.suggText = ""
                    view.suggNew = out.second
                    view.suggs = out.first
                    view.stripChanged()
                }
            }
        }
    }

    /** Pure: the same inputs always give the same strip. Runs off the UI thread. */
    private fun buildSuggs(
        word: String, tok: String, nums: Boolean, lastW: String, prevW: String,
        off: String?, ar: Boolean
    ): Triple<List<String>, List<Boolean>, List<String>> {
        val zones = ArrayList<String>(MAX_SUGG)
        val kinds = ArrayList<Boolean>(MAX_SUGG)  // true = a whole new word
        val cuts = ArrayList<String>(MAX_SUGG)    // what each one replaces, or ""

        fun offer(text: String, whole: Boolean, cut: String = "") {
            if (zones.size >= MAX_SUGG || text.isEmpty()) return
            if (zones.contains(text)) return
            zones.add(text); kinds.add(whole); cuts.add(cut)
        }

        // The pieces of an address go first and are kept out of the cache key's
        // way: they come from the run under the cursor, which outlives the word
        // buffer, so they are the only thing on the strip once he has typed the
        // dot or the colon that ended the word.
        if (Store.kbPredict && Store.kbLearn && tok.isNotEmpty()) {
            UserDict.piecesFor(tok)?.let { offer(it, false, tok) }
            UserDict.shapeFor(tok)?.let { offer(it, false, tok) }
        }

        // The number page. A dictionary of 215,000 words has nothing to say to a
        // man typing a phone number, which is why the strip sat empty there —
        // every source feeding it was looking words up. These look numbers up.
        if (Store.kbPredict && Store.kbLearn) {
            val digits = tok.isNotEmpty() && tok.all { it.isDigit() }
            if (digits) {
                // a number of his that starts the way this one does
                for (t in UserDict.numbersFor(tok, 3)) offer(t, false, tok)
            } else if (nums && tok.isEmpty()) {
                // nothing typed yet on a page whose whole subject is numbers:
                // the ones he writes most, and the date, which he writes daily
                offer(UserDict.todayLikeHis(), true)
                for (t in UserDict.numbersFor("", 3)) offer(t, true)
            }
        }

        // a repair the engine was not sure enough to make goes first, where one
        // tap takes it and ignoring it costs nothing
        if (off != null && word.isEmpty()) offer(off, true)

        if (Store.kbPredict) {
            // what usually follows the finished word comes first — it is the stronger
            // guess once a word is done
            // The sentence so far, and whatever of the next word is already on the
            // screen. While a word is half typed those two used to be asked apart —
            // and so the strongest thing the keyboard knew went unused at exactly
            // the moment it was most use.
            if (word.isNotEmpty() && lastW.isNotEmpty()) {
                val mine = if (Store.kbLearn)
                    UserDict.nextWith(prevW, lastW, word, ar, MAX_SUGG)
                else emptyList()
                for (w in mine +
                    Dict.nextAfterPrefix(prevW, lastW, word, ar, MAX_SUGG)) {
                    if (zones.size >= MAX_SUGG) break
                    if (w != word) offer(w, false)
                }
            }

            // once nothing is being typed, what follows the finished sentence
            if (word.isEmpty() && lastW.isNotEmpty()) {
                val mine = if (Store.kbLearn)
                    UserDict.nextTri(prevW, lastW, ar, 3) +
                        UserDict.next(lastW, ar, 4)
                else emptyList()
                for (w in mine + Dict.nextAfter(prevW, lastW, ar, 6)) {
                    if (zones.size >= MAX_SUGG) break
                    offer(w, true)
                }
            }

            // then every completion of the word being typed
            if (word.isNotEmpty()) {
                // An address or number he has typed before, offered first: it is
                // the longest thing on the strip and the one he would otherwise
                // have to get exactly right by hand.
                // The whole address, when he has typed this one before: the
                // longest thing on the strip and the one he would otherwise have
                // to get exactly right by hand.
                if (Store.kbLearn) for (t in UserDict.tokensFor(word, 2)) offer(t, false)
                // a line he writes often, offered whole rather than a word at a time
                if (Store.kbLearn) UserDict.phrase(word, ar)?.let { offer(it, false) }

                val mine =
                    if (Store.kbLearn) UserDict.predict(word, ar, 4) else emptyList()
                for (w in mine + Dict.predict(word, ar, MAX_SUGG)) {
                    if (zones.size >= MAX_SUGG) break
                    // A completion he has only ever written with punctuation after
                    // it arrives with that punctuation: offering him "https" while
                    // he is at "ht" is offering him the easy half.
                    val g = (if (Store.kbLearn) UserDict.glued(w) else null) ?: w
                    if (g != word) offer(g, false)
                }
            }

            // Last, and only to fill a zone still empty: what tends to follow the
            // word he has just finished typing but not yet spaced. Measured, this
            // is worth nothing once the two sources above have had their pick — it
            // used to come first, and it was taking their places.
            if (word.isNotEmpty() && zones.size < MAX_SUGG &&
                (Dict.known(word, ar) || UserDict.isOwn(word, ar))
            ) {
                val mine = if (Store.kbLearn)
                    UserDict.nextTri(lastW, word, ar, 3) +
                        UserDict.next(word, ar, 4)
                else emptyList()
                for (w in mine + Dict.nextAfter(lastW, word, ar, 6)) {
                    if (zones.size >= MAX_SUGG) break
                    offer(w, true)
                }
            }
        }

        return Triple(zones, kinds, cuts)
    }

    /** A combining Arabic vowel mark, which sits on a letter rather than beside it. */
    private fun isMark(c: Char): Boolean =
        (c in '\u064B'..'\u0652') || c == '\u0670' || c == '\u0653' ||
            c == '\u0654' || c == '\u0655'

    /**
     * Takes the run of non-space characters just typed and offers it to the
     * token store, which decides whether it is the kind of thing worth keeping.
     */
    private fun piecesBeforeCursor(ic: InputConnection) {
        try {
            val before = ic.getTextBeforeCursor(80, 0)?.toString() ?: return
            if (before.isEmpty()) return
            var i = before.length
            while (i > 0 && !before[i - 1].isWhitespace()) i--
            if (i >= before.length) return
            UserDict.seenPieces(before.substring(i))
        } catch (_: Throwable) {
        }
    }

    private fun learnTokenBeforeCursor(ic: InputConnection) {
        try {
            val before = ic.getTextBeforeCursor(80, 0)?.toString() ?: return
            if (before.isEmpty()) return
            var i = before.length
            while (i > 0 && !before[i - 1].isWhitespace()) i--
            if (i >= before.length) return
            UserDict.seenToken(before.substring(i))
        } catch (_: Throwable) {
        }
    }

    private fun isWordBreak(c: Char): Boolean =
        c == ' ' || c == '\n' || c == '\t' || c == '.' || c == ',' || c == '!' ||
            c == '?' || c == '؟' || c == '،' || c == ':' || c == ';' || c == '-'

    // ---------------- feedback ----------------

    /** Looked up once; fetching a system service on every keystroke is not free. */
    private var audio: AudioManager? = null

    /**
     * The click and the buzz, on a thread of their own.
     *
     * Both are calls across into the system, and both were being made on the
     * thread that draws the keys, in the middle of handling the touch — so every
     * letter waited on the audio service before it could be painted. Neither has
     * anything to tell us and neither needs to happen in any particular order
     * against the text, so neither belongs in the way.
     *
     * A thread of its own rather than the worker that thinks about words: a
     * click that arrives late because a dictionary search was running in front
     * of it is worse than no click.
     */
    private val tap by lazy {
        android.os.HandlerThread("huc-tap", android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
            .also { it.start() }
    }
    private val tapper by lazy { Handler(tap.looper) }

    private fun feedback() {
        val sound = Store.kbSound
        val buzz = Store.kbVibrate
        if (!sound && !buzz) return
        try {
            tapper.post {
                if (sound) {
                    try {
                        val am = audio ?: (getSystemService(Context.AUDIO_SERVICE)
                            as AudioManager).also { audio = it }
                        am.playSoundEffect(AudioManager.FX_KEYPRESS_STANDARD, 0.35f)
                    } catch (_: Throwable) {
                    }
                }
                if (buzz) buzz()
            }
        } catch (_: Throwable) {
        }
    }

    /**
     * The buzz, driven straight off the vibrator.
     *
     * performHapticFeedback is a View method and a View may only be touched on
     * the thread that drew it, so it cannot come here. The vibrator is a system
     * service and can be called from anywhere, and on 29 and up it has the
     * system's own key-click waveform, which is the same buzz by another road.
     */
    private var buzzer: android.os.Vibrator? = null

    private fun buzz() {
        try {
            val v = buzzer ?: (getSystemService(Context.VIBRATOR_SERVICE)
                as android.os.Vibrator).also { buzzer = it }
            if (!v.hasVibrator()) return
            val fx = if (android.os.Build.VERSION.SDK_INT >= 29) {
                android.os.VibrationEffect.createPredefined(
                    android.os.VibrationEffect.EFFECT_CLICK
                )
            } else {
                android.os.VibrationEffect.createOneShot(12L, 60)
            }
            v.vibrate(fx)
        } catch (_: Throwable) {
        }
    }
}
