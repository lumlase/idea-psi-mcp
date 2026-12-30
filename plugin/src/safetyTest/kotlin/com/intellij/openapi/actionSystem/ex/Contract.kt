package com.intellij.openapi.actionSystem.ex
import com.intellij.openapi.actionSystem.*
interface AnActionListener {
 fun beforeActionPerformed(action: AnAction, event: AnActionEvent) {}
 fun beforeEditorTyping(c: Char, context: DataContext) {}
}
