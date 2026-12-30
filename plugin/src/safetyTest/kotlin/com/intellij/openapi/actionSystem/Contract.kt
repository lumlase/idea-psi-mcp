package com.intellij.openapi.actionSystem
class Project(val basePath: String?)
open class AnAction
class AnActionEvent(val project: Project?)
interface DataContext
object CommonDataKeys { val PROJECT = Key() }
class Key { fun getData(context: DataContext): Project? = null }
