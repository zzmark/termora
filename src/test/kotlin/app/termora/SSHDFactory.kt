package app.termora

import org.junit.jupiter.api.DynamicTest
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.images.builder.ImageFromDockerfile
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.Path

data class SshdTarget(
    val name: String,
    val directory: Path,
) {
    val imageTag: String
        get() = "termora-sshd-" + name.lowercase().replace(Regex("[^a-z0-9._-]"), "-")
}

object SSHDFactory {
    private val sshdRootDir = Path("src/test/resources/sshd")
    private val images = ConcurrentHashMap<SshdTarget, ImageFromDockerfile>()

    val allTargets: List<SshdTarget> by lazy {
        Files.list(sshdRootDir).use { stream ->
            stream.filter { Files.isDirectory(it) && Files.isRegularFile(it.resolve("Dockerfile")) }
                .map { SshdTarget(it.fileName.toString(), it) }
                .sorted(Comparator.comparing(SshdTarget::name))
                .toList()
        }.also { check(it.isNotEmpty()) { "No {name}/Dockerfile targets found under $sshdRootDir" } }
    }

    fun dynamicTests(
        targets: List<SshdTarget> = allTargets,
        test: (SshdTarget) -> Unit,
    ): List<DynamicTest> = targets.map { target ->
        DynamicTest.dynamicTest(target.name) { test(target) }
    }

    fun imageFor(target: SshdTarget): ImageFromDockerfile {
        return images.computeIfAbsent(target) {
            ImageFromDockerfile(it.imageTag, false)
                .withFileFromPath(".", it.directory)
        }
    }

    fun newContainer(
        target: SshdTarget,
        hostKeyTypes: String? = null,
        publicKey: String? = null,
        passwordAccess: Boolean = true,
        userName: String = "foo",
        userPassword: String = "pass",
    ): GenericContainer<*> {
        val container = GenericContainer(imageFor(target))
            .withEnv("USER_NAME", userName)
            .withEnv("USER_PASSWORD", userPassword)
            .withEnv("PASSWORD_ACCESS", passwordAccess.toString())
            .withExposedPorts(2222)
            .waitingFor(Wait.forListeningPort())
            .withStartupTimeout(Duration.ofSeconds(60))

        if (!hostKeyTypes.isNullOrBlank()) {
            container.withEnv("HOST_KEY_TYPES", hostKeyTypes)
        }
        if (!publicKey.isNullOrBlank()) {
            container.withEnv("PUBLIC_KEY", publicKey)
        }
        return container
    }

    fun hostFor(
        container: GenericContainer<*>,
        userName: String = "foo",
        authentication: Authentication = Authentication.No.copy(
            type = AuthenticationType.Password,
            password = "pass",
        ),
        options: Options = Options.Default,
    ): Host {
        return Host(
            name = container.containerName,
            protocol = "SSH",
            host = "127.0.0.1",
            port = container.getMappedPort(2222),
            username = userName,
            authentication = authentication,
            options = options,
        )
    }

    fun <T> withContainer(
        target: SshdTarget,
        hostKeyTypes: String? = null,
        publicKey: String? = null,
        passwordAccess: Boolean = true,
        userName: String = "foo",
        userPassword: String = "pass",
        block: (GenericContainer<*>, Host) -> T,
    ): T {
        return newContainer(
            target = target,
            hostKeyTypes = hostKeyTypes,
            publicKey = publicKey,
            passwordAccess = passwordAccess,
            userName = userName,
            userPassword = userPassword,
        ).use { container ->
            container.start()
            val authentication = if (passwordAccess) {
                Authentication.No.copy(type = AuthenticationType.Password, password = userPassword)
            } else {
                Authentication.No
            }
            block(container, hostFor(container, userName = userName, authentication = authentication))
        }
    }
}
