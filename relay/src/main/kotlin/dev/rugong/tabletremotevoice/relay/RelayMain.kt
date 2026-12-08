// SPDX-License-Identifier: GPL-3.0-only

package dev.rugong.tabletremotevoice.relay

import dev.rugong.tabletremotevoice.protocol.RelayCodec
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    val token = System.getenv("RELAY_TOKEN")?.trim().orEmpty()
    if (token.isEmpty()) {
        System.err.println("缺少环境变量 RELAY_TOKEN。不会监听，也不会使用仓库里的默认令牌。")
        exitProcess(2)
    }
    val host = System.getenv("RELAY_HOST")?.trim().takeUnless { it.isNullOrEmpty() } ?: "0.0.0.0"
    val port = System.getenv("RELAY_PORT")?.toIntOrNull() ?: RelayCodec.DEFAULT_PORT
    val selfSigned = args.contains("--self-signed")
    val storePath = System.getenv("RELAY_KEYSTORE")?.trim().takeUnless { it.isNullOrEmpty() }
    val storePassword = System.getenv("RELAY_KEYSTORE_PASSWORD") ?: "changeit"
    val (store, cleanup) = when {
        storePath != null -> loadStore(Path.of(storePath), storePassword.toCharArray()) to null
        selfSigned -> ephemeralStore(storePassword.toCharArray())
        else -> {
            System.err.println("请提供 RELAY_KEYSTORE，或在本地测试时加上 --self-signed。明文端口不会打开。")
            exitProcess(2)
        }
    }
    val server = RelayServer(token, store, storePassword.toCharArray(), host, port)
    server.start()
    Runtime.getRuntime().addShutdownHook(Thread {
        server.stop()
        cleanup?.invoke()
    })
    val names = store.aliases()
    var certificate = store.getCertificate("relay")
    while (certificate == null && names.hasMoreElements()) {
        certificate = store.getCertificate(names.nextElement())
    }
    if (certificate is java.security.cert.X509Certificate) {
        val fingerprint = java.security.MessageDigest.getInstance("SHA-256")
            .digest(certificate.encoded)
            .joinToString("") { "%02x".format(it) }
        println("证书 SHA-256：$fingerprint")
    }
    println(
        "平板遥控语音中继已监听 $host:${server.port}（TLS）。" +
            "示例生产地址 ${RelayCodec.EXAMPLE_HOST}:${RelayCodec.DEFAULT_PORT}。" +
            "只转发持有同一令牌的一只平板和一台 Mac。音频不写磁盘。",
    )
    Thread.currentThread().join()
}

internal fun loadStore(path: Path, password: CharArray): KeyStore {
    val store = KeyStore.getInstance("PKCS12")
    Files.newInputStream(path).use { store.load(it, password) }
    return store
}

internal fun ephemeralStore(password: CharArray): Pair<KeyStore, () -> Unit> {
    val dir = Files.createTempDirectory("tablet-relay-tls")
    val file = dir.resolve("relay.p12")
    val process = ProcessBuilder(
        "keytool", "-genkeypair",
        "-alias", "relay",
        "-keyalg", "RSA",
        "-keysize", "2048",
        "-validity", "3",
        "-storetype", "PKCS12",
        "-keystore", file.toString(),
        "-storepass", String(password),
        "-keypass", String(password),
        "-dname", "CN=tablet-remote-voice-relay",
        "-noprompt",
    ).redirectErrorStream(true).start()
    val output = process.inputStream.readBytes().toString(Charsets.UTF_8)
    val code = process.waitFor()
    if (code != 0) {
        file.toFile().delete()
        dir.toFile().delete()
        System.err.println(output)
        exitProcess(2)
    }
    val store = loadStore(file, password)
    return store to {
        file.toFile().delete()
        dir.toFile().delete()
    }
}
