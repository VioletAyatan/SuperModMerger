package ankol.mod.merger.core

import ankol.mod.merger.constants.ErrorLevel
import ankol.mod.merger.domain.MergeContext
import ankol.mod.merger.tools.ErrorReporter
import ankol.mod.merger.tools.Localizations.t
import org.antlr.v4.runtime.ANTLRErrorListener
import org.antlr.v4.runtime.Parser
import org.antlr.v4.runtime.RecognitionException
import org.antlr.v4.runtime.Recognizer
import org.antlr.v4.runtime.atn.ATNConfigSet
import org.antlr.v4.runtime.dfa.DFA
import java.util.*

class SyntaxErrorListener(val context: MergeContext) : ANTLRErrorListener {

    override fun syntaxError(
        recognizer: Recognizer<*, *>,
        offendingSymbol: Any?, // 词法错误时 ANTLR 传入 null
        line: Int,
        charPositionInLine: Int,
        msg: String,
        e: RecognitionException?
    ) {
        ErrorReporter.addErrorReport(
            ErrorLevel.WARNING,
            context.mergeModName,
            context.currentFileName,
            t("ERROR_SYNTAX_REASON", line, charPositionInLine, msg),
            t("ERROR_SYNTAX_WARNING_NOTICE")
        )
    }

    override fun reportAmbiguity(
        recognizer: Parser?,
        dfa: DFA?,
        startIndex: Int,
        stopIndex: Int,
        exact: Boolean,
        ambigAlts: BitSet?,
        configs: ATNConfigSet?
    ) {
    }

    override fun reportAttemptingFullContext(
        recognizer: Parser?,
        dfa: DFA?,
        startIndex: Int,
        stopIndex: Int,
        conflictingAlts: BitSet?,
        configs: ATNConfigSet?
    ) {
    }

    override fun reportContextSensitivity(
        recognizer: Parser?,
        dfa: DFA?,
        startIndex: Int,
        stopIndex: Int,
        prediction: Int,
        configs: ATNConfigSet?
    ) {
    }

}
