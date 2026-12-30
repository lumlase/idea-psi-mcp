package dev.lumlase.idea

import com.google.gson.*
import com.intellij.ide.ApplicationInitializedListener
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.extensions.PluginId
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.util.Computable
import com.intellij.openapi.vfs.LocalFileSystem
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.*
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.nio.file.Path
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionHandler
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.GZIPOutputStream
import java.lang.management.ManagementFactory

/** Separate stateless MCP control plane: no native project resolver and no borrowed project. */
class AgentIdeaControlStartup : ApplicationInitializedListener {
    override suspend fun execute() {
        try {
            AgentIdeaRuntimeService.getInstance().startControl()
        } catch (e: Exception) {
            Logger.getInstance(AgentIdeaControlStartup::class.java).warn("IDEA control MCP unavailable", e)
        }
    }
}

class AgentIdeaControl(private val port: Int, private val scope: CoroutineScope) : Disposable {
    private val gson = GsonBuilder().serializeNulls().create()
    private val files = LeaseFiles(AgentIdeaToolset.engine)
    private val shadow = ShadowDiagnostics()
    private val semantic = SemanticQueries()
    private val outline = FileOutline()
    private val symbolSearch = SymbolSearch()
    private val symbolBody = SymbolBody()
    private val maintenance = AgentIdeaMaintenance()
    private val toolset = AgentIdeaToolset()
    private val cachedPluginVersion: String by lazy {
        PluginManagerCore.getPlugin(PluginId.getId(AgentIdeaConfig.PLUGIN_ID))?.version ?: "UNKNOWN"
    }
    private val cachedIdeBuild: String by lazy {
        com.intellij.openapi.application.ApplicationInfo.getInstance().build.asString()
    }
    private val cachedBuildInfo: JsonElement by lazy {
        javaClass.getResourceAsStream("/agent-idea-build.json")?.bufferedReader()?.use {
            JsonParser.parseReader(it)
        } ?: JsonNull.INSTANCE
    }
    private val cachedSharedIndexesEnabled: Boolean by lazy {
        val sharedIndexes = PluginManagerCore.getPlugin(PluginId.getId("intellij.indexing.shared.core"))
        sharedIndexes != null && !PluginManagerCore.isDisabled(sharedIndexes.pluginId)
    }
    private val cachedBundledJdkAvailable: Boolean by lazy {
        val bundledJdk = Path.of(com.intellij.openapi.application.PathManager.getHomePath(), "jdk-shared-indexes")
        runCatching {
            java.nio.file.Files.newDirectoryStream(bundledJdk, "*.ijx").use { it.iterator().hasNext() }
        }.getOrDefault(false)
    }
    private val cachedToolSchemas: List<Map<String, Any>> by lazy { buildToolSchemas() }
    private val cachedToolsListResultJson: String by lazy { gson.toJson(mapOf("tools" to cachedToolSchemas)) }
    private val toolSchemasByName: Map<String, Map<String, Any>> by lazy {
        cachedToolSchemas.associateBy { it["name"] as String }
    }
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", port), 32)
    private val busyBody = """{"jsonrpc":"2.0","id":null,"error":{"code":-32001,"message":"CONTROL_SERVER_BUSY"}}""".toByteArray(Charsets.UTF_8)
    private val executor = ThreadPoolExecutor(
        4, 8, 60L, TimeUnit.SECONDS,
        ArrayBlockingQueue(32), Executors.defaultThreadFactory(),
        RejectedExecutionHandler { task, _ ->
            if (task is ExchangeTask) task.rejectBusy(busyBody)
        },
    )
    private val batchRpcExecutor = Executors.newFixedThreadPool(4) { r ->
        Thread(r, "agent-idea-control-batch").apply { isDaemon = true }
    }
    private val sequence = AtomicLong()
    private val requests = AtomicLong()
    private val failures = AtomicLong()
    private val failureCounts = ConcurrentHashMap<String, AtomicLong>()
    @Volatile private var lastFailureCode: String? = null
    @Volatile private var lastFailureAt: Long? = null
    @Volatile private var cachedCapacity: Capacity? = null
    @Volatile private var cachedCapacityExpiresAtMs: Long = 0L
    private val backgroundFileOperations = AtomicLong()
    private val readActionChecks = AtomicLong()
    private val edtChecks = AtomicLong()
    private val edtWorkNanos = AtomicLong()
    private val gzipResponses = AtomicLong()
    private val gzipSavedBytes = AtomicLong()
    private val compactResponses = AtomicLong()
    private val batchRequests = AtomicLong()
    private val batchItems = AtomicLong()
    private val startedAt = System.currentTimeMillis()
    private val maintenanceJob: Job

    private class ExchangeTask(
        private val exchange: HttpExchange,
        private val handler: (HttpExchange) -> Unit,
    ) : Runnable {
        override fun run() = handler(exchange)
        fun rejectBusy(body: ByteArray) {
            runCatching {
                exchange.responseHeaders.set("Content-Type", "application/json")
                exchange.sendResponseHeaders(503, body.size.toLong())
                exchange.responseBody.write(body)
            }
            runCatching { exchange.close() }
        }
    }

    init {
        server.createContext("/mcp") { exchange ->
            executor.execute(ExchangeTask(exchange) { ex ->
                try {
                    val origin = ex.requestHeaders.getFirst("Origin")
                    val host = ex.requestHeaders.getFirst("Host")
                    if (host !in setOf("127.0.0.1:$port", "localhost:$port") ||
                        origin != null && origin !in setOf("http://127.0.0.1:$port", "http://localhost:$port")) {
                        ex.sendResponseHeaders(403, -1); return@ExchangeTask
                    }
                    if (ex.requestURI.path != "/mcp") { ex.sendResponseHeaders(404, -1); return@ExchangeTask }
                    if (ex.requestMethod != "POST") { ex.sendResponseHeaders(405, -1); return@ExchangeTask }
                    val contentType = ex.requestHeaders.getFirst("Content-Type")?.substringBefore(';')?.trim()
                    if (contentType == null || !contentType.equals("application/json", ignoreCase = true)) {
                        ex.sendResponseHeaders(415, -1); return@ExchangeTask
                    }
                    val bytes = ex.requestBody.readNBytes(1_048_577)
                    if (bytes.size > 1_048_576) { ex.sendResponseHeaders(413, -1); return@ExchangeTask }
                    val compact = ex.requestHeaders.getFirst("X-Agent-Idea-Compact")?.trim() == "1"
                    val parsed = runCatching { JsonParser.parseString(bytes.toString(Charsets.UTF_8)) }.getOrNull()
                    if (parsed == null) {
                        writeJsonResponse(ex, serializeRpcElement(error(JsonNull.INSTANCE, -32700, "Invalid JSON request")))
                        return@ExchangeTask
                    }
                    if (parsed.isJsonArray) {
                        val arr = parsed.asJsonArray
                        if (arr.size() == 0 || arr.size() > MAX_RPC_BATCH) {
                            writeJsonResponse(ex, serializeRpcElement(error(JsonNull.INSTANCE, -32600, "Invalid JSON-RPC batch size")))
                            return@ExchangeTask
                        }
                        batchRequests.incrementAndGet()
                        batchItems.addAndGet(arr.size().toLong())
                        val elemList = arr.toList()
                        val allReadOnly = elemList.all { isReadOnlyBatchItem(it) }
                        val rawResponses: List<ByteArray?> = if (allReadOnly && elemList.size >= 2) {
                            val futures: List<Future<ByteArray?>> = elemList.map { elem ->
                                batchRpcExecutor.submit(Callable { executeSingleRpcToBytes(elem, compact) })
                            }
                            futures.map { it.get() }
                        } else {
                            elemList.map { elem -> executeSingleRpcToBytes(elem, compact) }
                        }
                        val nonNull = rawResponses.filterNotNull()
                        if (nonNull.isEmpty()) {
                            ex.sendResponseHeaders(202, -1)
                        } else {
                            val out = ByteArrayOutputStream(nonNull.sumOf { it.size } + nonNull.size + 2)
                            out.write('['.code)
                            nonNull.forEachIndexed { idx, chunk ->
                                if (idx > 0) out.write(','.code)
                                out.write(chunk)
                            }
                            out.write(']'.code)
                            writeJsonResponse(ex, out.toByteArray())
                        }
                        return@ExchangeTask
                    }
                    if (!parsed.isJsonObject) {
                        writeJsonResponse(ex, serializeRpcElement(error(JsonNull.INSTANCE, -32600, "Invalid JSON-RPC request")))
                        return@ExchangeTask
                    }
                    val respBytes = executeSingleRpcToBytes(parsed, compact)
                    if (respBytes == null) {
                        ex.sendResponseHeaders(202, -1)
                    } else {
                        writeJsonResponse(ex, respBytes)
                    }
                } catch (e: Exception) {
                    Logger.getInstance(AgentIdeaControl::class.java).warn("Control MCP request failed: ${e.javaClass.simpleName}")
                } finally { ex.close() }
            })
        }
        server.start()
        maintenanceJob = scope.launch {
            while (isActive) {
                delay(30_000)
                runCatching { AgentIdeaToolset.reclaimIdleProjects() }
                    .onFailure { Logger.getInstance(AgentIdeaControl::class.java).warn("Idle project maintenance failed", it) }
            }
        }
    }
    override fun dispose() {
        maintenanceJob.cancel()
        server.stop(0)
        batchRpcExecutor.shutdownNow()
        executor.shutdownNow()
    }
    private fun serializeRpcElement(obj: Any): ByteArray =
        (obj as? ByteArray) ?: gson.toJson(obj).toByteArray(Charsets.UTF_8)

    private fun writeJsonResponse(ex: HttpExchange, rawBody: ByteArray) {
        val acceptGzip = ex.requestHeaders.getFirst("Accept-Encoding")
            ?.contains("gzip", ignoreCase = true) == true
        ex.responseHeaders.set("Content-Type", "application/json")
        ex.responseHeaders.set("Vary", "Accept-Encoding")
        if (acceptGzip && rawBody.size >= GZIP_MIN_BYTES) {
            val compressed = ByteArrayOutputStream(rawBody.size / 2).use { baos ->
                GZIPOutputStream(baos).use { gz -> gz.write(rawBody) }
                baos.toByteArray()
            }
            gzipResponses.incrementAndGet()
            gzipSavedBytes.addAndGet((rawBody.size - compressed.size).coerceAtLeast(0).toLong())
            ex.responseHeaders.set("Content-Encoding", "gzip")
            ex.sendResponseHeaders(200, compressed.size.toLong())
            ex.responseBody.write(compressed)
        } else {
            ex.sendResponseHeaders(200, rawBody.size.toLong())
            ex.responseBody.write(rawBody)
        }
    }

    private fun isReadOnlyBatchItem(elem: JsonElement): Boolean {
        if (!elem.isJsonObject) return false
        val obj = elem.asJsonObject
        val method = obj.get("method")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString ?: return false
        if (method in setOf("tools/list", "ping", "initialize")) return true
        if (method != "tools/call") return false
        val name = obj.getAsJsonObject("params")?.get("name")
            ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString ?: return false
        return name in READONLY_BATCH_TOOLS
    }

    private fun executeSingleRpcToBytes(elem: JsonElement, compact: Boolean = false): ByteArray? {
        if (!elem.isJsonObject) {
            return serializeRpcElement(error(JsonNull.INSTANCE, -32600, "Invalid Request"))
        }
        val reqObj = elem.asJsonObject
        val response = try {
            respond(reqObj, compact)
        } catch (_: IllegalArgumentException) {
            error(reqObj.get("id") ?: JsonNull.INSTANCE, -32602, "Invalid arguments")
        } catch (_: IllegalStateException) {
            error(reqObj.get("id") ?: JsonNull.INSTANCE, -32600, "Invalid request")
        }
        return response?.let { serializeRpcElement(it) }
    }
    private fun error(id: JsonElement, code: Int, message: String): Map<String, Any> =
        mapOf("jsonrpc" to "2.0", "id" to id, "error" to mapOf("code" to code, "message" to message))
    private fun respond(request: JsonObject, compact: Boolean = false): Any? {
        val id = request.get("id") ?: JsonNull.INSTANCE
        if (request.get("jsonrpc")?.asString != "2.0") return error(id, -32600, "JSON-RPC 2.0 required")
        val method = request.get("method")?.asString ?: return error(id, -32600, "Missing method")
        if (id.isJsonNull) return if (method.startsWith("notifications/")) null else error(id, -32600, "Request id required")
        val params = request.getAsJsonObject("params") ?: JsonObject()
        val result: Any = when (method) {
            "initialize" -> mapOf("protocolVersion" to "2025-03-26", "capabilities" to mapOf("tools" to mapOf("listChanged" to false)),
                "serverInfo" to mapOf("name" to AgentIdeaConfig.CONTROL_SERVER_NAME, "version" to pluginVersion()))
            "ping" -> emptyMap<String, Any>()
            "tools/list" -> {
                return """{"jsonrpc":"2.0","id":${gson.toJson(id)},"result":$cachedToolsListResultJson}""".toByteArray(Charsets.UTF_8)
            }
            "tools/call" -> {
                val key = "control:${sequence.incrementAndGet()}"
                val name = params.get("name")?.asString ?: return error(id, -32602, "Missing tool name")
                val args = params.getAsJsonObject("arguments") ?: JsonObject()
                if (name !in toolSchemasByName) return error(id, -32602, "Unknown tool")
                if (name in FILE_BARRIER_TOOLS) ProjectSafety.barrier.enter(key)
                try {
                    requests.incrementAndGet()
                    val output = invoke(name, args)
                    val failed = (output as? Map<*, *>)?.get("ok") == false ||
                        (output as? JsonObject)?.get("ok")?.let { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean && !it.asBoolean } == true
                    if (failed) {
                        failures.incrementAndGet()
                        recordFailure(extractFailureCode(output))
                    }
                    val outputJson = gson.toJson(output)
                    if (compact) {
                        compactResponses.incrementAndGet()
                        return """{"jsonrpc":"2.0","id":${gson.toJson(id)},"result":{"content":[],"structuredContent":$outputJson,"isError":$failed}}""".toByteArray(Charsets.UTF_8)
                    }
                    return """{"jsonrpc":"2.0","id":${gson.toJson(id)},"result":{"content":[{"type":"text","text":${gson.toJson(outputJson)}}],"structuredContent":$outputJson,"isError":$failed}}""".toByteArray(Charsets.UTF_8)
                } catch (e: Exception) {
                    failures.incrementAndGet()
                    val code = e.message?.take(64)?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                    recordFailure(code)
                    val errPayload = mapOf("ok" to false, "error" to (e.message?.take(200) ?: e.javaClass.simpleName))
                    mapOf(
                        "content" to listOf(mapOf("type" to "text", "text" to gson.toJson(errPayload))),
                        "structuredContent" to errPayload,
                        "isError" to true,
                    )
                } catch (e: VirtualMachineError) {
                    throw e
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    failures.incrementAndGet()
                    val code = t.message?.take(64)?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
                    recordFailure(code)
                    val errPayload = mapOf("ok" to false, "error" to (t.message?.take(200) ?: t.javaClass.simpleName))
                    mapOf(
                        "content" to listOf(mapOf("type" to "text", "text" to gson.toJson(errPayload))),
                        "structuredContent" to errPayload,
                        "isError" to true,
                    )
                } finally { if (name in FILE_BARRIER_TOOLS) ProjectSafety.barrier.leave(key) }
            }
            else -> return error(id, -32601, "Method not found")
        }
        return mapOf("jsonrpc" to "2.0", "id" to id, "result" to result)
    }
    private fun invoke(name: String, args: JsonObject): Any {
        val schema = toolSchemasByName.getValue(name)["inputSchema"] as Map<*, *>
        val properties = schema["properties"] as Map<*, *>
        require(args.keySet().all { it in properties }) { "UNKNOWN_ARGUMENT" }
        fun text(key: String): String = args.get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
            ?: throw IllegalArgumentException("String required: $key")
        fun paths(key: String): List<String> = args.getAsJsonArray(key)?.map {
            require(it.isJsonPrimitive && it.asJsonPrimitive.isString); it.asString
        } ?: throw IllegalArgumentException("Array required: $key")
        fun optionalPositiveInt(key: String): Int? {
            val raw = args.get(key) ?: return null
            if (raw.isJsonNull) return null
            require(raw.isJsonPrimitive && raw.asJsonPrimitive.isNumber) { "Positive integer required: $key" }
            val num = raw.asJsonPrimitive.asDouble
            require(num.isFinite() && num >= 1.0 && num <= Int.MAX_VALUE && num % 1.0 == 0.0) {
                "Positive integer required: $key"
            }
            return num.toInt()
        }
        fun optionalNonNegativeInt(key: String): Int? {
            val raw = args.get(key) ?: return null
            if (raw.isJsonNull) return null
            require(raw.isJsonPrimitive && raw.asJsonPrimitive.isNumber) { "Non-negative integer required: $key" }
            val num = raw.asJsonPrimitive.asDouble
            require(num.isFinite() && num >= 0.0 && num <= Int.MAX_VALUE && num % 1.0 == 0.0) {
                "Non-negative integer required: $key"
            }
            return num.toInt()
        }
        fun optionalBoolean(key: String, default: Boolean): Boolean {
            val raw = args.get(key) ?: return default
            if (raw.isJsonNull) return default
            require(raw.isJsonPrimitive && raw.asJsonPrimitive.isBoolean) { "Boolean required: $key" }
            return raw.asBoolean
        }
        fun optionalString(key: String): String? {
            val raw = args.get(key) ?: return null
            if (raw.isJsonNull) return null
            require(raw.isJsonPrimitive && raw.asJsonPrimitive.isString) { "String required: $key" }
            return raw.asString
        }
        return when (name) {
            "projects" -> JsonParser.parseString(maintenance.agent_idea_projects()).asJsonObject.apply {
                addProperty("nativeRoutingRequiresProject", false)
            }
            "project_acquire" -> attachOpenProjectsIfBlocked(JsonParser.parseString(toolset.agent_idea_project_acquire(
                text("projectRoot"), text("ownerId"), paths("probeFiles"), args.get("accessMode")?.asString ?: "files")).asJsonObject)
            "project_status" -> attachOpenProjectsIfBlocked(JsonParser.parseString(AgentIdeaToolset.controlStatus(text("leaseId"))).asJsonObject)
            "project_require_semantic" -> attachOpenProjectsIfBlocked(JsonParser.parseString(AgentIdeaToolset.requireSemantic(text("leaseId"))).asJsonObject)
            "project_release" -> JsonParser.parseString(toolset.agent_idea_project_release(text("leaseId")))
            "project_analysis_configure" -> {
                val preview = args.get("preview")?.let {
                    require(it.isJsonPrimitive && it.asJsonPrimitive.isBoolean) { "Boolean required: preview" }
                    it.asBoolean
                } ?: true
                val fingerprint = if (args.has("expectedFingerprint")) text("expectedFingerprint") else null
                ProjectAnalysis().configure(text("leaseId"), preview, fingerprint)
            }
            "health" -> health()
            "capabilities" -> IdeaCapabilities().inspect(if (args.has("toolName")) text("toolName") else null,
                if (args.has("q")) text("q") else null)
            "project_update_scope" -> JsonParser.parseString(AgentIdeaToolset.updateScope(text("leaseId"), paths("probeFiles")))
            "file_read" -> {
                val id = text("leaseId")
                val file = text("file_path")
                val startLine = optionalPositiveInt("startLine")
                val endLine = optionalPositiveInt("endLine")
                readSaved(id, listOf(file)) { resolved -> files.readResolved(id, file, resolved.single().second, startLine, endLine) }
            }
            "file_read_many" -> {
                val id = text("leaseId")
                val selected = paths("paths")
                val startLine = optionalPositiveInt("startLine")
                val endLine = optionalPositiveInt("endLine")
                readSaved(id, selected) { resolved -> files.readManyResolved(id, resolved, startLine, endLine) }
            }
            "file_search" -> {
                val id = text("leaseId")
                val selected = paths("paths")
                val ignoreCase = optionalBoolean("ignoreCase", false)
                val regex = optionalBoolean("regex", false)
                val contextLines = optionalNonNegativeInt("contextLines") ?: 0
                readSaved(id, selected) { resolved -> files.searchResolved(id, text("q"), resolved, ignoreCase, regex, contextLines) }
            }
            "file_search_many" -> {
                val id = text("leaseId")
                val selected = paths("paths")
                val ignoreCase = optionalBoolean("ignoreCase", false)
                val regex = optionalBoolean("regex", false)
                val contextLines = optionalNonNegativeInt("contextLines") ?: 0
                readSaved(id, selected) { resolved -> files.searchManyResolved(id, paths("queries"), resolved, ignoreCase, regex, contextLines) }
            }
            "file_replace" -> {
                val id = text("leaseId")
                val file = text("file_path")
                val prepared = readSaved(id, listOf(file)) { resolved ->
                    files.prepareReplacementResolved(id, file, resolved.single().second, text("expectedSha256"), text("oldText"), text("newText"))
                }
                onEdt {
                    checkDocuments(listOf(prepared.path))
                    ApplicationManager.getApplication().runWriteAction { files.commitReplacement(prepared) }
                    LocalFileSystem.getInstance().findFileByNioFile(prepared.path)?.refresh(false, false)
                }
                files.verifyReplacement(prepared)
            }
            "shadow_diagnostics" -> {
                val projectPath = text("projectPath")
                val filePath = text("filePath")
                val content = optionalString("content")
                val errorsOnly = optionalBoolean("errorsOnly", false)
                val timeoutMs = optionalPositiveInt("timeoutMs") ?: ShadowDiagnostics.DEFAULT_TIMEOUT_MS
                shadow.analyze(projectPath, filePath, content, errorsOnly, timeoutMs)
            }
            "shadow_diagnostics_many" -> {
                val projectPath = text("projectPath")
                val filesArr = args.getAsJsonArray("files") ?: throw IllegalArgumentException("Array required: files")
                val filePairs = filesArr.map { elem ->
                    require(elem.isJsonObject) { "Object required in files" }
                    val obj = elem.asJsonObject
                    require(obj.keySet().all { it in setOf("filePath", "content") }) { "UNKNOWN_FILE_ITEM_KEY" }
                    val fp = obj.get("filePath")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
                        ?: throw IllegalArgumentException("String required: files[].filePath")
                    val contentElem = obj.get("content")
                    val ct = when {
                        contentElem == null || contentElem.isJsonNull -> null
                        contentElem.isJsonPrimitive && contentElem.asJsonPrimitive.isString -> contentElem.asString
                        else -> throw IllegalArgumentException("String required: files[].content")
                    }
                    fp to ct
                }
                val errorsOnly = optionalBoolean("errorsOnly", false)
                val timeoutMs = optionalPositiveInt("timeoutMs") ?: ShadowDiagnostics.DEFAULT_TIMEOUT_MS
                shadow.analyzeMany(projectPath, filePairs, errorsOnly, timeoutMs)
            }
            "symbol_context_readonly" -> {
                val projectPath = text("projectPath")
                val filePath = text("filePath")
                val line = optionalPositiveInt("line")
                val column = optionalPositiveInt("column")
                val symbolName = args.get("symbolName")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
                val pathPrefix = args.get("pathPrefix")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
                val excludeTests = optionalBoolean("excludeTests", false)
                val impact = optionalBoolean("impact", false)
                val maxResults = optionalPositiveInt("maxResults") ?: 50
                val timeoutMs = optionalPositiveInt("timeoutMs") ?: 5000
                semantic.queryReadOnly(projectPath, filePath, line, column, impact, maxResults, timeoutMs, symbolName, pathPrefix, excludeTests)
            }
            "file_outline_readonly" -> {
                val projectPath = text("projectPath")
                val filePath = text("filePath")
                val content = args.get("content")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
                val includeFields = optionalBoolean("includeFields", false)
                val maxDepth = optionalPositiveInt("maxDepth") ?: FileOutline.DEFAULT_MAX_DEPTH
                val maxItems = optionalPositiveInt("maxItems") ?: FileOutline.DEFAULT_MAX_ITEMS
                outline.outline(projectPath, filePath, content, includeFields, maxDepth, maxItems)
            }
            "file_outline_many" -> {
                val projectPath = text("projectPath")
                val filesArr = args.getAsJsonArray("files") ?: throw IllegalArgumentException("Array required: files")
                val filePairs = filesArr.map { elem ->
                    require(elem.isJsonObject) { "Object required in files" }
                    val obj = elem.asJsonObject
                    require(obj.keySet().all { it in setOf("filePath", "content") }) { "UNKNOWN_OUTLINE_FILE_ITEM_KEY" }
                    val fp = obj.get("filePath")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
                        ?: throw IllegalArgumentException("String required: files[].filePath")
                    val contentElem = obj.get("content")
                    val ct = when {
                        contentElem == null || contentElem.isJsonNull -> null
                        contentElem.isJsonPrimitive && contentElem.asJsonPrimitive.isString -> contentElem.asString
                        else -> throw IllegalArgumentException("String required: files[].content")
                    }
                    fp to ct
                }
                val includeFields = optionalBoolean("includeFields", false)
                val maxDepth = optionalPositiveInt("maxDepth") ?: FileOutline.DEFAULT_MAX_DEPTH
                val maxItems = optionalPositiveInt("maxItems") ?: FileOutline.DEFAULT_MAX_ITEMS
                outline.outlineMany(projectPath, filePairs, includeFields, maxDepth, maxItems)
            }
            "symbol_search_readonly" -> {
                val projectPath = text("projectPath")
                val query = text("query")
                val kind = args.get("kind")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString ?: "all"
                val pathPrefix = args.get("pathPrefix")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
                val includeLibraries = optionalBoolean("includeLibraries", false)
                val limit = optionalPositiveInt("limit") ?: SymbolSearch.DEFAULT_LIMIT
                val timeoutMs = optionalPositiveInt("timeoutMs") ?: SymbolSearch.DEFAULT_TIMEOUT_MS
                symbolSearch.search(projectPath, query, kind, pathPrefix, includeLibraries, limit, timeoutMs)
            }
            "call_hierarchy_readonly" -> {
                val projectPath = text("projectPath")
                val filePath = text("filePath")
                val line = optionalPositiveInt("line")
                val column = optionalPositiveInt("column")
                val symbolName = optionalString("symbolName")
                val pathPrefix = optionalString("pathPrefix")
                val excludeTests = optionalBoolean("excludeTests", false)
                val depth = optionalPositiveInt("depth") ?: 2
                val maxNodes = optionalPositiveInt("maxNodes") ?: 40
                val timeoutMs = optionalPositiveInt("timeoutMs") ?: 5000
                val direction = args.get("direction")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString ?: "incoming"
                semantic.callHierarchyReadOnly(projectPath, filePath, line, column, depth, maxNodes, timeoutMs, direction, symbolName, pathPrefix, excludeTests)
            }
            "type_hierarchy_readonly" -> {
                val projectPath = text("projectPath")
                val filePath = text("filePath")
                val line = optionalPositiveInt("line")
                val column = optionalPositiveInt("column")
                val symbolName = optionalString("symbolName")
                val pathPrefix = optionalString("pathPrefix")
                val excludeTests = optionalBoolean("excludeTests", false)
                val direction = args.get("direction")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString ?: "both"
                val depth = optionalPositiveInt("depth") ?: 2
                val maxNodes = optionalPositiveInt("maxNodes") ?: 40
                val timeoutMs = optionalPositiveInt("timeoutMs") ?: 5000
                semantic.typeHierarchyReadOnly(projectPath, filePath, line, column, direction, depth, maxNodes, timeoutMs, symbolName, pathPrefix, excludeTests)
            }
            "symbol_body_readonly" -> {
                val projectPath = text("projectPath")
                val filePath = text("filePath")
                val line = optionalPositiveInt("line")
                val column = optionalPositiveInt("column")
                val symbolName = args.get("symbolName")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
                val content = args.get("content")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
                val includeDoc = optionalBoolean("includeDoc", true)
                val maxLines = optionalPositiveInt("maxLines") ?: SymbolBody.DEFAULT_MAX_LINES
                symbolBody.readBody(projectPath, filePath, line, column, symbolName, content, includeDoc, maxLines)
            }
            else -> error("UNKNOWN_TOOL")
        }
    }

    private fun <T> readSaved(id: String, selected: List<String>, operation: (List<Pair<String, Path>>) -> T): T {
        check(!ApplicationManager.getApplication().isDispatchThread) { "BACKGROUND_FILE_IO_REQUIRED" }
        require(selected.isNotEmpty() && selected.size <= 32) { "INVALID_PATHS" }
        val resolved = files.declaredPaths(id, selected)
        val paths = resolved.map { it.second }
        onReadAction { checkDocuments(paths) }
        val result = operation(resolved)
        backgroundFileOperations.incrementAndGet()
        onReadAction { checkDocuments(paths) }
        return result
    }

    private fun onReadAction(operation: () -> Unit) {
        ApplicationManager.getApplication().runReadAction(Computable {
            operation()
            readActionChecks.incrementAndGet()
        })
    }

    private fun checkDocuments(paths: List<Path>) {
        val manager = FileDocumentManager.getInstance()
        if (manager.unsavedDocuments.isEmpty()) return
        for (path in paths) {
            val vf = LocalFileSystem.getInstance().findFileByNioFile(path)
            val doc = vf?.let { manager.getCachedDocument(it) }
            check(doc == null || !manager.isDocumentUnsaved(doc)) { "UNSAVED_DOCUMENT" }
        }
    }

    private fun onEdt(operation: () -> Unit) {
        var failure: Throwable? = null
        ApplicationManager.getApplication().invokeAndWait {
            val started = System.nanoTime()
            try {
                operation()
            } catch (error: Throwable) {
                failure = error
            } finally {
                edtChecks.incrementAndGet()
                edtWorkNanos.addAndGet(System.nanoTime() - started)
            }
        }
        failure?.let { throw it }
    }

    private fun openProjectsList(): List<String> = ProjectManager.getInstance().openProjects
        .filterNot { it.isDisposed }
        .mapNotNull { canonicalPathOrNull(it.basePath) }
        .filterNot { AgentIdeaConfig.isBlockedAggregateRootPath(it) }
        .distinct()
        .take(32)

    private fun attachOpenProjectsIfBlocked(obj: JsonObject): JsonObject {
        val reason = obj.get("fallbackReason")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
        if (reason == "BACKGROUND_PROJECT_NOT_OPEN") {
            obj.add("openProjects", gson.toJsonTree(openProjectsList()))
        }
        return obj
    }

    private fun extractFailureCode(output: Any): String {
        if (output is Map<*, *>) {
            val err = output["error"]
            if (err is Map<*, *>) {
                (err["code"] as? String)?.take(64)?.let { return it }
            }
            (err as? String)?.take(64)?.let { return it }
        } else if (output is JsonObject) {
            val err = output.get("error")
            if (err != null && err.isJsonObject) {
                err.asJsonObject.get("code")?.takeIf { it.isJsonPrimitive }?.asString?.take(64)?.let { return it }
            }
            err?.takeIf { it.isJsonPrimitive }?.asString?.take(64)?.let { return it }
        }
        return "TOOL_FAILURE"
    }

    private fun recordFailure(rawCode: String) {
        val code = rawCode.trim().ifEmpty { "UNKNOWN" }.take(64)
        val key = if (failureCounts.containsKey(code) || failureCounts.size < 64) code else "OTHER"
        failureCounts.computeIfAbsent(key) { AtomicLong() }.incrementAndGet()
        lastFailureCode = code
        lastFailureAt = System.currentTimeMillis()
    }

    private fun pluginVersion(): String = cachedPluginVersion

    private fun sampleCapacityCached(): Capacity {
        val now = System.currentTimeMillis()
        cachedCapacity?.let { cached ->
            if (now < cachedCapacityExpiresAtMs) return cached
        }
        val fresh = sampleCapacity()
        cachedCapacity = fresh
        cachedCapacityExpiresAtMs = now + CAPACITY_CACHE_TTL_MS
        return fresh
    }

    private fun health(): Map<String, Any?> {
        val snapshot = AgentIdeaToolset.engine.snapshot()
        val now = System.currentTimeMillis()
        val active = snapshot.leases.filter { !it.released && it.expiresAt > now }
        val semantic = active.filter { it.accessMode != "files" }.distinctBy { it.projectPath }
        val queued = semantic.map { AgentIdeaToolset.engine.status(it.id, renew = false) }.filter { it.state == "QUEUED" }
        val runtime = Runtime.getRuntime()
        val capacity = sampleCapacityCached()
        val blockedCount = snapshot.leases.count { it.semanticBlockReason == "BACKGROUND_PROJECT_NOT_OPEN" }
        return mapOf(
            "pluginVersion" to pluginVersion(),
            "projectOpeningPolicy" to "EXISTING_PROJECTS_ONLY",
            "protocolRevision" to 2,
            "minimumSkillVersion" to "1.2.0",
            "minimumSkillProtocol" to 2,
            "maximumSkillProtocol" to 2,
            "ideBuild" to cachedIdeBuild,
            "build" to cachedBuildInfo,
            "uptimeMs" to now - startedAt,
            "requests" to requests.get(),
            "failures" to failures.get(),
            "failureCounts" to failureCounts.mapValues { it.value.get() },
            "lastFailureCode" to lastFailureCode,
            "lastFailureAt" to lastFailureAt,
            "activeFileLeases" to active.count { it.accessMode == "files" },
            "activeSemanticLeases" to active.count { it.accessMode != "files" },
            "semanticBlockCounts" to mapOf("BACKGROUND_PROJECT_NOT_OPEN" to blockedCount),
            "openProjects" to openProjectsList(),
            "queuedProjects" to queued.size,
            "projectPool" to mapOf("idleRetentionMs" to 120_000,
                "startupLimit" to AgentIdeaToolset.engine.startupLimit(capacity),
                "maximumStartingProjects" to 2,
                "warmProjects" to snapshot.projects.keys.mapNotNull { path ->
                    val remaining = AgentIdeaToolset.engine.idleReuseRemainingMs(path)
                    if (remaining > 0) mapOf("projectPath" to path, "remainingMs" to remaining) else null
                }),
            "dependencyReuse" to mapOf("sharedIndexesPluginEnabled" to cachedSharedIndexesEnabled,
                "bundledJdkIndexesAvailable" to cachedBundledJdkAvailable, "management" to "IDE_MANAGED",
                "sourceAnalysisIsolation" to "PER_WORKTREE",
                "projectIndexHitVerified" to false),
            "queues" to queued.map { mapOf("projectPath" to it.projectPath, "reason" to it.queueReason, "blockingProjects" to it.blockingProjects) },
            "diagnostics" to AgentIdeaRuntimeService.getInstance().diagnostics.metrics(),
            "shadowDiagnostics" to ShadowDiagnostics.metrics(),
            "semanticQueries" to SemanticQueries.metrics(),
            "fileOutline" to FileOutline.metrics(),
            "symbolSearch" to SymbolSearch.metrics(),
            "symbolBody" to SymbolBody.metrics(),
            "fileIo" to mapOf("backgroundOperations" to backgroundFileOperations.get(),
                "readActionChecks" to readActionChecks.get(),
                "edtChecks" to edtChecks.get(), "edtWorkNanos" to edtWorkNanos.get()),
            "transport" to mapOf("gzipResponses" to gzipResponses.get(),
                "gzipSavedBytes" to gzipSavedBytes.get(),
                "gzipMinBytes" to GZIP_MIN_BYTES,
                "compactResponses" to compactResponses.get(),
                "batchRequests" to batchRequests.get(),
                "batchItems" to batchItems.get()),
            "heapUsedBytes" to runtime.totalMemory() - runtime.freeMemory(),
            "heapCommittedBytes" to runtime.totalMemory(),
            "heapMaxBytes" to runtime.maxMemory(),
            "threadCount" to ManagementFactory.getThreadMXBean().threadCount,
            "capacity" to capacity,
        )
    }

    private fun toolSchemas(): List<Map<String, Any>> = cachedToolSchemas

    private fun buildToolSchemas(): List<Map<String, Any>> {
        val descriptions = mapOf(
            "capabilities" to "Inspect native tools with filters intact. Optional q (1-80 characters) filters tool names literally, case-insensitively; alternatively toolName returns a complete inputSchema. Metadata only, not execution proof; never opens projects or enables tools.",
            "project_analysis_configure" to "Preview dependency-closed module loading and generated-directory exclusions. Requires an exclusively leased managed semantic project. Applying requires preview=false and its exact fingerprint. Backs up IDE metadata and returns readback. Other leases, manual takeover, unsaved documents, native tasks and unknown AI sessions veto changes.",
            "health" to "Read plugin/source identity, lease counts, diagnostic queue/cache limits, file IO counters and memory. Never renews a lease.",
            "project_update_scope" to "Add explicitly requested existing files inside this lease worktree. Maximum 32 probes, retains ownership and the same lease. Does not open a file-only project.",
            "file_read_many" to "Read up to 8 declared UTF-8 files in one background request, at most 1 MiB total. Optional startLine/endLine (1-based inclusive) slice returned text while keeping full-file sha256.",
            "file_search_many" to "Search up to 8 literal queries across declared paths in one background pass, at most 100 total matches.",
            "projects" to "List projects without opening, renewing leases, or requiring a projectPath.",
            "project_acquire" to "Bind the exact registered worktree. Default accessMode=files never opens or indexes a project. Declare existing probeFiles. A lease does not grant collaboration write permission.",
            "project_status" to "Renew and poll the same lease without a control project. nativeAnalysisRequired means use native agent_idea_project_status with the exact returned projectPath for diagnostics.",
            "project_require_semantic" to "Request semantic access for the exact already-open project only. Never opens or focuses a window; unavailable targets retain file IO and report BACKGROUND_PROJECT_NOT_OPEN.",
            "project_release" to "Release only this lease. Existing safety vetoes remain; never deletes source or worktrees.",
            "file_read" to "Read one declared UTF-8 file, bounded to 256 KiB, without opening a project. Optional startLine/endLine (1-based inclusive) slice text while always returning full-file sha256; never semantic evidence.",
            "file_search" to "Literal search of declared paths only, at most 100 matches; no project or indexing.",
            "file_replace" to "Replace exactly one occurrence in one existing declared UTF-8 file. Requires the last read sha256. Rejects stale bytes, symlinks and unsaved IDE documents. No create/delete/rename. Read back after transport failure; never replay blindly.",
            "shadow_diagnostics" to "Run in-memory non-physical PSI diagnostics against an already-open IDEA project using provided text content (<= 256 KiB). Zero disk writes and never accesses V4 FUSE mounts. Multi-file cross-references against unmerged edits require Build verification.",
            "shadow_diagnostics_many" to "Run in-memory non-physical PSI diagnostics for 1-8 files (<= 512 KiB total) in one RPC round-trip against an already-open IDEA project. Zero disk writes and never accesses V4 FUSE mounts.",
            "symbol_context_readonly" to "Read-only, lease-free PSI declaration/references/implementations (and optional impact/relatedTests) for an already-open project without opening windows or taking leases; safe for V4 Plan B baseline queries.",
            "file_outline_readonly" to "Read-only, lease-free PSI structure outline (classes, methods, functions with 1-based line/column) for an open-project file or optional in-memory content.",
            "file_outline_many" to "Read-only, lease-free batch PSI structure outline for 1-8 files in one RPC round-trip (open-project or optional in-memory content <= 512 KiB total).",
            "symbol_search_readonly" to "Read-only, lease-free project-wide symbol index search (class/method/field, pathPrefix, exact line/column) backed by IDEA indexes without taking leases.",
            "call_hierarchy_readonly" to "Read-only, lease-free multi-hop incoming/outgoing/both call chain (depth 1-3 BFS with entryPoints, leafCallees and relatedTests) for an already-open project without taking leases.",
            "type_hierarchy_readonly" to "Read-only, lease-free multi-hop supertypes/subtypes type hierarchy (depth 1-3 BFS with supertypes, subtypes, and relatedTests) for an already-open project without taking leases.",
            "symbol_body_readonly" to "Read-only, lease-free exact symbol source body extraction by (line, column) or symbolName (open-project physical file or optional in-memory content) without taking leases.")
        val fields = mapOf(
            "capabilities" to listOf("toolName", "q"),
            "project_analysis_configure" to listOf("leaseId", "preview", "expectedFingerprint"),
            "health" to emptyList(), "project_update_scope" to listOf("leaseId", "probeFiles"),
            "file_read_many" to listOf("leaseId", "paths", "startLine", "endLine"), "file_search_many" to listOf("leaseId", "queries", "paths", "ignoreCase", "regex", "contextLines"),
            "projects" to emptyList(), "project_acquire" to listOf("projectRoot", "ownerId", "probeFiles", "accessMode"),
            "project_status" to listOf("leaseId"), "project_require_semantic" to listOf("leaseId"), "project_release" to listOf("leaseId"),
            "file_read" to listOf("leaseId", "file_path", "startLine", "endLine"), "file_search" to listOf("leaseId", "q", "paths", "ignoreCase", "regex", "contextLines"),
            "file_replace" to listOf("leaseId", "file_path", "expectedSha256", "oldText", "newText"),
            "shadow_diagnostics" to listOf("projectPath", "filePath", "content", "errorsOnly", "timeoutMs"),
            "shadow_diagnostics_many" to listOf("projectPath", "files", "errorsOnly", "timeoutMs"),
            "symbol_context_readonly" to listOf("projectPath", "filePath", "line", "column", "symbolName", "pathPrefix", "excludeTests", "impact", "maxResults", "timeoutMs"),
            "file_outline_readonly" to listOf("projectPath", "filePath", "content", "includeFields", "maxDepth", "maxItems"),
            "file_outline_many" to listOf("projectPath", "files", "includeFields", "maxDepth", "maxItems"),
            "symbol_search_readonly" to listOf("projectPath", "query", "kind", "pathPrefix", "includeLibraries", "limit", "timeoutMs"),
            "call_hierarchy_readonly" to listOf("projectPath", "filePath", "line", "column", "symbolName", "pathPrefix", "excludeTests", "depth", "maxNodes", "timeoutMs", "direction"),
            "type_hierarchy_readonly" to listOf("projectPath", "filePath", "line", "column", "symbolName", "pathPrefix", "excludeTests", "direction", "depth", "maxNodes", "timeoutMs"),
            "symbol_body_readonly" to listOf("projectPath", "filePath", "line", "column", "symbolName", "content", "includeDoc", "maxLines"))
        return fields.map { (name, names) ->
            val properties = names.associateWith { key -> when (key) {
                "files" -> mapOf(
                    "type" to "array",
                    "minItems" to 1,
                    "maxItems" to if (name == "file_outline_many") FileOutline.MAX_BATCH_FILES else ShadowDiagnostics.MAX_BATCH_FILES,
                    "items" to mapOf(
                        "type" to "object",
                        "properties" to mapOf(
                            "filePath" to mapOf("type" to "string"),
                            "content" to mapOf("type" to "string"),
                        ),
                        "required" to listOf("filePath"),
                        "additionalProperties" to false,
                    ),
                )
                "paths", "probeFiles", "queries" -> mapOf("type" to "array", "items" to mapOf("type" to "string"), "minItems" to 1,
                    "maxItems" to if (key == "queries" || name == "file_read_many") 8 else 32)
                "preview", "errorsOnly", "ignoreCase", "regex", "impact", "includeFields", "includeLibraries", "includeDoc", "excludeTests" -> mapOf("type" to "boolean", "default" to (key == "preview" || key == "includeDoc"))
                "accessMode" -> mapOf("type" to "string", "enum" to listOf("files", "semantic"), "default" to "files")
                "direction" -> if (name == "type_hierarchy_readonly") {
                    mapOf("type" to "string", "enum" to listOf("both", "subtypes", "supertypes"), "default" to "both")
                } else {
                    mapOf("type" to "string", "enum" to listOf("incoming", "outgoing", "both"), "default" to "incoming")
                }
                "kind" -> mapOf("type" to "string", "enum" to listOf("all", "class", "method", "field"), "default" to "all")
                "startLine", "endLine", "line", "column" -> mapOf("type" to "integer", "minimum" to 1)
                "maxLines" -> mapOf("type" to "integer", "minimum" to 1, "maximum" to 500, "default" to SymbolBody.DEFAULT_MAX_LINES)
                "contextLines" -> mapOf("type" to "integer", "minimum" to 0, "maximum" to 3, "default" to 0)
                "limit" -> mapOf("type" to "integer", "minimum" to 1, "maximum" to 50, "default" to SymbolSearch.DEFAULT_LIMIT)
                "maxDepth" -> mapOf("type" to "integer", "minimum" to 1, "maximum" to 4, "default" to FileOutline.DEFAULT_MAX_DEPTH)
                "maxItems" -> mapOf("type" to "integer", "minimum" to 1, "maximum" to 200, "default" to FileOutline.DEFAULT_MAX_ITEMS)
                "depth" -> mapOf("type" to "integer", "minimum" to 1, "maximum" to 3, "default" to 2)
                "maxNodes" -> mapOf("type" to "integer", "minimum" to 1, "maximum" to 100, "default" to 40)
                "maxResults" -> mapOf("type" to "integer", "minimum" to 1, "maximum" to 100, "default" to 50)
                "timeoutMs" -> if (name in setOf("symbol_context_readonly", "symbol_search_readonly", "call_hierarchy_readonly", "type_hierarchy_readonly")) {
                    mapOf("type" to "integer", "minimum" to 100, "maximum" to 10_000, "default" to 5000)
                } else {
                    mapOf("type" to "integer", "minimum" to ShadowDiagnostics.MIN_TIMEOUT_MS, "maximum" to ShadowDiagnostics.MAX_TIMEOUT_MS, "default" to ShadowDiagnostics.DEFAULT_TIMEOUT_MS)
                }
                else -> mapOf("type" to "string")
            } }
            mapOf("name" to name, "description" to descriptions.getValue(name), "inputSchema" to mapOf("type" to "object",
                "properties" to properties, "required" to names.filter { it !in setOf("accessMode", "preview", "expectedFingerprint", "toolName", "startLine", "endLine", "errorsOnly", "timeoutMs", "ignoreCase", "regex", "contextLines", "impact", "maxResults", "content", "includeFields", "maxDepth", "maxItems", "kind", "pathPrefix", "excludeTests", "includeLibraries", "limit", "depth", "maxNodes", "direction", "line", "column", "symbolName", "includeDoc", "maxLines") && !(name == "capabilities" && it == "q") }, "additionalProperties" to false))
        }
    }

    companion object {
        private const val GZIP_MIN_BYTES = 2048
        private const val MAX_RPC_BATCH = 16
        private const val CAPACITY_CACHE_TTL_MS = 2000L
        private val FILE_BARRIER_TOOLS = setOf("file_read", "file_read_many", "file_search", "file_search_many", "file_replace")
        private val READONLY_BATCH_TOOLS = setOf(
            "health",
            "projects",
            "capabilities",
            "file_outline_readonly",
            "file_outline_many",
            "symbol_search_readonly",
            "symbol_context_readonly",
            "call_hierarchy_readonly",
            "type_hierarchy_readonly",
            "symbol_body_readonly",
            "shadow_diagnostics",
            "shadow_diagnostics_many",
        )
    }
}
