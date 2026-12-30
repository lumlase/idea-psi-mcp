package dev.lumlase.idea

import com.intellij.codeInsight.daemon.ProblemHighlightFilter
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiPlainTextFile

/** TextMate supplies token colouring, not language diagnostics. Keep editor colouring intact. */
class SemanticAnalysisFilter : ProblemHighlightFilter() {
    override fun shouldHighlight(file: PsiFile) = true
    override fun shouldProcessInBatch(file: PsiFile): Boolean =
        !AgentIdeaToolset.isBoundProject(file.project.basePath) || supported(file)

    companion object {
        fun supported(file: PsiFile): Boolean =
            file !is PsiPlainTextFile && !file.fileType.isBinary &&
                file.language.id.lowercase() !in setOf("textmate", "text", "any")
    }
}
