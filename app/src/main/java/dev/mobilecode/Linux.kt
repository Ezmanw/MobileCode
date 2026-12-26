package dev.mobilecode

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import android.system.Os
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** The Alpine userland opencode runs in: installing it and starting programs inside it. */
class Linux(private val context: Context) {
    private class Download(val url: String, val algorithm: String, val digest: String)
    private class Target(val alpine: Download, val opencode: Download)

    private val lib = context.applicationInfo.nativeLibraryDir
    private val base = File(context.filesDir, "linux")
    val root = File(base, "root")
    private val tmp = File(base, "tmp")
    private val links = File(base, "lib")
    private val fake = File(base, "fake")
    private val installed = File(base, "installed")

    val isInstalled get() = installed.isFile && installed.readText() == VERSION

    fun install(progress: (String) -> Unit) {
        val target = Build.SUPPORTED_ABIS.firstNotNullOfOrNull { TARGETS[it] }
            ?: throw IOException("Only 64-bit ARM and x86 devices are supported")
        installed.delete()
        listOf(root, tmp).forEach { it.mkdirs() }

        // Updating only replaces opencode, so projects and installed packages stay.
        if (!File(root, "etc/mobilecode-ready").exists()) {
            fetch(target.alpine, "Downloading Linux", progress) { Tar.extractGz(it, root.toPath()) }
            progress("Installing git and tools…")
            run("apk add --no-cache $PACKAGES", progress)
            File(root, "root/projects").mkdirs()
            File(root, "root/.config/opencode").mkdirs()
            File(root, "root/.config/opencode/AGENTS.md").writeText(ABOUT)
            File(root, "etc/mobilecode-ready").writeText("1")
        }
        fetch(target.opencode, "Downloading opencode", progress) { input ->
            Tar.extractGz(input, root.toPath()) { if (it == "package/bin/opencode") "usr/local/bin/opencode" else null }
        }
        progress("Checking opencode…")
        run("opencode --version", progress)
        installed.writeText(VERSION)
    }

    /** Starts a shell command as (fake) root inside the userland. */
    fun start(command: String, env: Map<String, String> = emptyMap()): Process {
        prepare()
        val shared = context.getExternalFilesDir(null)
        val args = mutableListOf(
            "$lib/libproot.so", "--kill-on-exit", "--link2symlink", "-0", "-r", root.path, "-w", "/root/projects",
            "-b", "/dev", "-b", "/proc", "-b", "/sys", "-b", "${tmp.path}:/dev/shm",
        )
        // Android hides these from apps; programs that count CPUs need them.
        for (name in FAKE_PROC.keys) args += listOf("-b", "${fake.path}/$name:/proc/$name")
        if (shared != null) args += listOf("-b", "${shared.path}:/shared")
        args += listOf("/bin/sh", "-c", "unset LD_LIBRARY_PATH PROOT_LOADER PROOT_TMP_DIR; $command")

        val builder = ProcessBuilder(args).redirectErrorStream(true)
        builder.environment().apply {
            clear()
            put("LD_LIBRARY_PATH", links.path)
            put("PROOT_LOADER", "$lib/libproot_loader.so")
            put("PROOT_TMP_DIR", tmp.path)
            put("HOME", "/root")
            put("PATH", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
            put("LANG", "C.UTF-8")
            put("TERM", "xterm-256color")
            put("SHELL", "/bin/bash")
            putAll(env)
        }
        return builder.start().also { it.outputStream.close() }
    }

    private fun run(command: String, progress: (String) -> Unit) {
        val process = start(command)
        val tail = ArrayDeque<String>()
        process.inputStream.bufferedReader().forEachLine {
            tail.addLast(it)
            if (tail.size > 15) tail.removeFirst()
            progress(it)
        }
        val code = process.waitFor()
        if (code != 0) throw IOException("`$command` failed ($code)\n${tail.joinToString("\n")}")
    }

    /** Redone on every start: the library directory moves on app updates, DNS moves with the network. */
    private fun prepare() {
        listOf(tmp, links, fake, File(root, "root/projects")).forEach { it.mkdirs() }
        for ((name, file) in mapOf("libtalloc.so.2" to "libtalloc.so", "libandroid-shmem.so" to "libandroid-shmem.so")) {
            val link = File(links, name)
            link.delete()
            Os.symlink("$lib/$file", link.path)
        }
        FAKE_PROC.forEach { (name, text) -> File(fake, name).writeText(text) }
        writeDns()
    }

    fun writeDns() {
        val etc = File(root, "etc")
        if (!etc.isDirectory) return
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val current = manager.getLinkProperties(manager.activeNetwork)?.dnsServers.orEmpty()
            .filterNot { it.isLinkLocalAddress }.mapNotNull { it.hostAddress }
        File(etc, "resolv.conf").writeText((current + PUBLIC_DNS).distinct().take(3).joinToString("") { "nameserver $it\n" })
    }

    private fun fetch(from: Download, label: String, progress: (String) -> Unit, use: (java.io.InputStream) -> Unit) {
        progress("$label…")
        val file = File(context.cacheDir, "download")
        try {
            val connection = URL(from.url).openConnection() as HttpURLConnection
            connection.connectTimeout = 30_000
            connection.readTimeout = 60_000
            if (connection.responseCode != 200) throw IOException("$label failed: HTTP ${connection.responseCode}")
            val total = connection.contentLengthLong
            val digest = MessageDigest.getInstance(from.algorithm)
            var done = 0L
            var shown = -1L
            connection.inputStream.use { input ->
                file.outputStream().use { out ->
                    val buffer = ByteArray(1 shl 16)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        digest.update(buffer, 0, n)
                        done += n
                        val percent = if (total > 0) done * 100 / total else 0
                        if (percent != shown) progress("$label… $percent%").also { shown = percent }
                    }
                }
            }
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            if (actual != from.digest) throw IOException("$label failed: the file is corrupt or incomplete. Try again.")
            progress("Unpacking…")
            file.inputStream().use(use)
        } finally {
            file.delete()
        }
    }

    private companion object {
        const val OPENCODE = "1.19.6"
        const val ALPINE = "https://dl-cdn.alpinelinux.org/alpine/v3.25/releases"
        const val NPM = "https://registry.npmjs.org"
        const val VERSION = "alpine-3.25 opencode-$OPENCODE"
        const val PACKAGES = "bash git ripgrep curl openssh-client-default ca-certificates libstdc++ libgcc"
        val PUBLIC_DNS = listOf("1.1.1.1", "8.8.8.8")

        val TARGETS = mapOf(
            "arm64-v8a" to Target(
                Download("$ALPINE/aarch64/alpine-minirootfs-3.25.1-aarch64.tar.gz", "SHA-256", "ec3045bc27d4fdb0a6f4405f7f8a71058477832225c03f853f062e949d442964"),
                Download("$NPM/opencode-linux-arm64-musl/-/opencode-linux-arm64-musl-$OPENCODE.tgz", "SHA-512", "98429aa446b3de66178f6edbdaa5d04f475aef085500caf48688ccd443bb3b8c28eb75e22674d4567323e82dc1eaf87cca8e58ece345c2916aff6eb8fb8142c9"),
            ),
            "x86_64" to Target(
                Download("$ALPINE/x86_64/alpine-minirootfs-3.25.1-x86_64.tar.gz", "SHA-256", "b1382140c8e6c1b83d2aa7a1e2f1ea96d049110e9e75f79ea64af63ec0fa5a53"),
                Download("$NPM/opencode-linux-x64-baseline-musl/-/opencode-linux-x64-baseline-musl-$OPENCODE.tgz", "SHA-512", "a8277267b60cab0436283ee8f6eb14a80d41f01ee9a78c3f268ce537b36f54a1c120a138b7f85263356ca2f9ec24ad731e43d8fb261ae2a2b96101f7df7ffe63"),
            ),
        )

        val FAKE_PROC = mapOf(
            "stat" to buildString {
                val cpus = Runtime.getRuntime().availableProcessors()
                append("cpu  ${cpus * 1000} 0 ${cpus * 1000} ${cpus * 10000} 0 0 0 0 0 0\n")
                repeat(cpus) { append("cpu$it 1000 0 1000 10000 0 0 0 0 0 0\n") }
                append("intr 0\nctxt 0\nbtime 1700000000\nprocesses 1\nprocs_running 1\nprocs_blocked 0\n")
            },
            "loadavg" to "0.10 0.10 0.10 1/100 1000\n",
            "uptime" to "10000.00 10000.00\n",
        )

        val ABOUT = """
            # Environment
            You are running on the user's Android phone, in Alpine Linux under proot.
            - Install software with `apk add <package>`. You appear to be root, but have no real root access: no Docker, no systemd, no kernel features.
            - Programs must be built for musl. Prefer Alpine packages to prebuilt glibc binaries.
            - Projects live in /root/projects. To give the user a file, copy it to /shared, which is Android/data/dev.mobilecode/files on the phone.
        """.trimIndent() + "\n"
    }
}
