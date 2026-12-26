package kotllm.repl

import java.util.function.BiFunction

import org.jline.reader.Candidate
import org.jline.reader.LineReader
import org.jline.reader.impl.LineReaderImpl
import org.jline.terminal.Terminal
import org.jline.utils.InfoCmp.Capability

import kotllm.Runner
import kotllm.config.Paths

/** LineReader specialised for kotllm REPL.
 *
 * Overrides signal handling so that terminal resize (WINCH) dynamically
 * recomputes divider widths for both the upper prompt rule and the lower
 * pinned status footer, repositioning the prompt directly above the status
 * area at the bottom of the screen without line wrapping or drift.
 */
class ReplLineReader(
    terminal: Terminal,
    private val runner: Runner,
    private val chrome: Chrome,
    var onRedraw: (() -> Unit)? = null,
) : LineReaderImpl(terminal) {

    init {
        setVariable(LineReader.HISTORY_FILE, Paths.historyFile())
        setVariable(LineReader.SECONDARY_PROMPT_PATTERN, "")
        // Conversational prompts use '!' and '?' in normal prose and code;
        // csh-style history expansion (!1, !?, etc.) must not mangle input or fail.
        setOpt(LineReader.Option.DISABLE_EVENT_EXPANSION)
        setCompleter(
            ReplCompleter(
                { runner.config.listModels },
                { runner.rag?.names ?: emptyList() }
            )
        )
    }

    private var menuWasOpen = false

    /** Caps single-column candidate lists (such as the `/` command menu) so
     * they never exceed the available terminal height and trigger JLine's
     * blocking "do you wish to see all N possibilities?" prompt, which would
     * otherwise swallow the user's next keystroke (e.g. Backspace or the first
     * letter of a command) on a standard 24-row terminal. */
    override fun doList(
        possible: MutableList<Candidate>,
        completed: String?,
        runLoop: Boolean,
        escaper: BiFunction<CharSequence, Boolean, CharSequence>?,
        doMenu: Boolean
    ): Boolean {
        val maxLines = size.rows - Chrome.PromptRows - 1
        val fitted =
            if (maxLines > 0 && possible.size > maxLines && possible.any { it.descr() != null }) {
                possible.take(maxLines).toMutableList()
            } else {
                possible
            }
        return super.doList(fitted, completed, runLoop, escaper, doMenu)
    }

    override fun redisplay(flush: Boolean) {
        if (menuWasOpen && post == null) {
            menuWasOpen = false
            if (chrome.framed && !chrome.suspended) {
                onRedraw?.invoke()
                display.reset()
                redrawLine()
            }
        }
        super.redisplay(flush)
        if (post != null) {
            menuWasOpen = true
        }
    }

    override fun handleSignal(signal: Terminal.Signal) {
        if (signal == Terminal.Signal.WINCH) {
            doAutosuggestion = false
            size.copy(terminal.bufferSize)
            val cols = size.columns
            val rows = size.rows
            display.resize(rows, cols)

            val isMainPrompt = prompt != null && Prompt.isFramed(prompt.toString())

            if (chrome.framed && !chrome.suspended && isMainPrompt) {
                val caretCols = 2
                val inputLen = buf?.length() ?: 0
                val inputRows = maxOf(1, (caretCols + inputLen + cols - 1) / cols)
                val promptRows = 1 + inputRows
                val statusRows = 2
                val targetRow = maxOf(0, rows - statusRows - promptRows)

                try {
                    chrome.suspend()
                    val w = terminal.writer()
                    if (inputRows > 0) w.print("${Chrome.Esc}[${inputRows}A")
                    w.print("\r${Chrome.Esc}[0J")
                    w.flush()
                    terminal.puts(Capability.cursor_address, targetRow, 0)
                    terminal.flush()
                } catch (e: Exception) {
                } finally {
                    chrome.restore()
                }

                setPrompt(chrome.prompt(runner, cols))
                chrome.onResize(runner, size)
                redrawLine()
                redisplay()
            } else {
                if (isMainPrompt) setPrompt(chrome.prompt(runner, cols))
                if (chrome.framed) chrome.onResize(runner, size)
                super.handleSignal(signal)
            }
        } else {
            super.handleSignal(signal)
        }
    }
}
