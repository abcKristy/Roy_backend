package com.example.config

import com.example.external.ApnsEnvironment
import java.net.URI
import java.net.URISyntaxException
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeParseException

enum class AppEnvironment { LOCAL, PRODUCTION }

class PrivacyPolicyPublicationConfig(val file: Path, val version: String, val publishedAt: Instant) {
    init {
        require(version.isNotBlank() && version == version.trim() && version.none { it.isISOControl() } &&
            !version.startsWith("draft-", ignoreCase = true)
        ) { "AUTH_PRIVACY_POLICY_VERSION must be a valid production policy version" }
    }
}

/** Process configuration. Values are read from the JVM environment, not from Compose's .env file. */
class ServerConfig(
    val databaseUrl: String,
    val databaseUser: String,
    val databasePassword: String,
    val jwtSecret: String,
    val jwtTtl: Duration = Duration.ofMinutes(15),
    val refreshTtl: Duration = Duration.ofDays(30),
    val appEnvironment: AppEnvironment = AppEnvironment.LOCAL,
    val draftPrivacyEnabled: Boolean = false,
    val publicBaseUrl: URI? = null,
    val serverHost: String = "127.0.0.1",
    val migrationUser: String? = null,
    val migrationPassword: String? = null,
    val databaseMaxPoolSize: Int = 5,
    val databaseConnectionTimeoutMs: Long = 5_000,
    val databaseStatementTimeoutMs: Long = 5_000,
    val databaseLockTimeoutMs: Long = 1_000,
    val pushTokenEncryptionKeyBase64: String? = null,
    val dadataApiKey: String? = null,
    val avatarObjectStorage: AvatarObjectStorageConfig? = null,
    val ruStorePush: RuStorePushConfig? = null,
    val apnsPush: ApnsPushConfig? = null,
    val privacyPolicyPublication: PrivacyPolicyPublicationConfig? = null,
    val databasePoolJmxEnabled: Boolean = false,
    val dadataEnabled: Boolean = appEnvironment == AppEnvironment.PRODUCTION,
) {
    init {
        require(!databasePoolJmxEnabled || appEnvironment == AppEnvironment.LOCAL) {
            "DATABASE_POOL_JMX_ENABLED requires APP_ENV=local"
        }
        require(avatarObjectStorage == null || appEnvironment == AppEnvironment.PRODUCTION) {
            "Object Storage configuration requires APP_ENV=production"
        }
        require((ruStorePush == null && apnsPush == null) || appEnvironment == AppEnvironment.PRODUCTION) {
            "Push provider configuration requires APP_ENV=production"
        }
        require((ruStorePush == null && apnsPush == null) || !pushTokenEncryptionKeyBase64.isNullOrBlank()) {
            "Push provider configuration requires PUSH_TOKEN_ENCRYPTION_KEY_BASE64"
        }
        require((migrationUser == null) == (migrationPassword == null)) { "Migration credentials must be provided together" }
        require(databaseMaxPoolSize in 2..100) { "DATABASE_MAX_POOL_SIZE must be between 2 and 100" }
        require(databaseConnectionTimeoutMs in 500..60_000) { "DATABASE_CONNECTION_TIMEOUT_MS must be between 500 and 60000" }
        require(databaseStatementTimeoutMs in 100..60_000) { "DATABASE_STATEMENT_TIMEOUT_MS must be between 100 and 60000" }
        require(databaseLockTimeoutMs in 1 until databaseStatementTimeoutMs) { "DATABASE_LOCK_TIMEOUT_MS must be below statement timeout" }
        require(jwtTtl.nano == 0 && jwtTtl.seconds in 60..30L * 24 * 60 * 60) {
            "JWT_TTL_SECONDS must be between 60 and 2592000"
        }
        require(refreshTtl.nano == 0 && refreshTtl.seconds in 60..30L * 24 * 60 * 60) {
            "REFRESH_TTL_SECONDS must be between 60 and 2592000"
        }
        require(!draftPrivacyEnabled || appEnvironment == AppEnvironment.LOCAL) {
            "Draft privacy policy cannot be enabled in production"
        }
        if (draftPrivacyEnabled) require(serverHost.lowercase() in setOf("localhost", "127.0.0.1", "::1", "[::1]")) {
            "Draft privacy policy requires a loopback SERVER_HOST"
        }
        if (draftPrivacyEnabled) requireNotNull(publicBaseUrl) {
            "PUBLIC_BASE_URL is required for draft privacy policy"
        }
        publicBaseUrl?.let { url ->
            require(url.scheme in setOf("http", "https") && !url.host.isNullOrBlank() &&
                url.userInfo == null && url.query == null && url.fragment == null &&
                (url.path.isNullOrEmpty() || url.path == "/") && (url.port == -1 || url.port in 1..65535)
            ) { "PUBLIC_BASE_URL must be an HTTP(S) origin without a path, query or fragment" }
            if (draftPrivacyEnabled) require(url.host.orEmpty().lowercase() in setOf("localhost", "127.0.0.1", "[::1]", "::1")) {
                "Draft privacy policy requires a loopback PUBLIC_BASE_URL"
            }
        }
        require(privacyPolicyPublication == null || appEnvironment == AppEnvironment.PRODUCTION) {
            "Privacy policy publication requires APP_ENV=production"
        }
        require(privacyPolicyPublication == null || publicBaseUrl?.scheme == "https") {
            "Privacy policy publication requires an HTTPS PUBLIC_BASE_URL"
        }
    }

    companion object {
        fun fromEnvironment(environment: Map<String, String> = System.getenv()): ServerConfig {
            fun required(name: String): String = environment[name]
                ?.takeIf { it.isNotBlank() }
                ?: throw IllegalStateException("Missing required environment variable: $name")

            val databaseUrl = required("DATABASE_URL")
            require(databaseUrl.startsWith("jdbc:postgresql://")) {
                "DATABASE_URL must be a PostgreSQL JDBC URL"
            }
            val ttlSeconds = environment["JWT_TTL_SECONDS"]?.let { raw ->
                raw.toLongOrNull() ?: throw IllegalArgumentException("JWT_TTL_SECONDS must be an integer")
            } ?: 15L * 60
            val refreshTtlSeconds = environment["REFRESH_TTL_SECONDS"]?.let { raw ->
                raw.toLongOrNull() ?: throw IllegalArgumentException("REFRESH_TTL_SECONDS must be an integer")
            } ?: 30L * 24 * 60 * 60
            val appEnvironment = when (environment["APP_ENV"] ?: "production") {
                "local" -> AppEnvironment.LOCAL
                "production" -> AppEnvironment.PRODUCTION
                else -> throw IllegalArgumentException("APP_ENV must be local or production")
            }
            val draftPrivacyEnabled = when (environment["AUTH_DRAFT_POLICY_ENABLED"] ?: "false") {
                "true" -> true
                "false" -> false
                else -> throw IllegalArgumentException("AUTH_DRAFT_POLICY_ENABLED must be true or false")
            }
            val dadataEnabled = when (environment["DADATA_ENABLED"]) {
                null -> appEnvironment == AppEnvironment.PRODUCTION
                "true" -> true
                "false" -> false
                else -> throw IllegalArgumentException("DADATA_ENABLED must be true or false")
            }
            val databasePoolJmxEnabled = when (environment["DATABASE_POOL_JMX_ENABLED"] ?: "false") {
                "true" -> true
                "false" -> false
                else -> throw IllegalArgumentException("DATABASE_POOL_JMX_ENABLED must be true or false")
            }
            if (draftPrivacyEnabled) require(environment["APP_ENV"] == "local") {
                "APP_ENV=local must be set explicitly for draft privacy policy"
            }
            val publicBaseUrl = environment["PUBLIC_BASE_URL"]?.takeIf { it.isNotBlank() }?.let { raw ->
                try { URI(raw) } catch (_: URISyntaxException) {
                    throw IllegalArgumentException("PUBLIC_BASE_URL is invalid")
                }
            }
            val policySettings = listOf("AUTH_PRIVACY_POLICY_FILE", "AUTH_PRIVACY_POLICY_VERSION", "AUTH_PRIVACY_POLICY_PUBLISHED_AT")
            val privacyPolicyPublication = if (policySettings.any { !environment[it].isNullOrBlank() }) {
                val file = try {
                    Path.of(required("AUTH_PRIVACY_POLICY_FILE"))
                } catch (_: InvalidPathException) {
                    throw IllegalArgumentException("AUTH_PRIVACY_POLICY_FILE is invalid")
                }
                val publishedAt = try {
                    Instant.parse(required("AUTH_PRIVACY_POLICY_PUBLISHED_AT"))
                } catch (_: DateTimeParseException) {
                    throw IllegalArgumentException("AUTH_PRIVACY_POLICY_PUBLISHED_AT must be an ISO-8601 instant")
                }
                PrivacyPolicyPublicationConfig(file, required("AUTH_PRIVACY_POLICY_VERSION"), publishedAt)
            } else null

            fun intSetting(name: String, default: Int): Int = environment[name]?.let {
                it.toIntOrNull() ?: throw IllegalArgumentException("$name must be an integer")
            } ?: default
            fun longSetting(name: String, default: Long): Long = environment[name]?.let {
                it.toLongOrNull() ?: throw IllegalArgumentException("$name must be an integer")
            } ?: default
            val avatarStorageSettings = listOf(
                "AVATAR_STORAGE_BUCKET",
                "AVATAR_STORAGE_KMS_KEY_ID",
                "AVATAR_STORAGE_ACCESS_KEY_ID",
                "AVATAR_STORAGE_SECRET_ACCESS_KEY",
            )
            val avatarObjectStorage = if (avatarStorageSettings.any { !environment[it].isNullOrBlank() }) AvatarObjectStorageConfig(
                bucket = required("AVATAR_STORAGE_BUCKET"),
                kmsKeyId = required("AVATAR_STORAGE_KMS_KEY_ID"),
                accessKeyId = required("AVATAR_STORAGE_ACCESS_KEY_ID"),
                secretAccessKey = required("AVATAR_STORAGE_SECRET_ACCESS_KEY"),
            ) else null
            val ruStorePush = if (listOf("RUSTORE_PROJECT_ID", "RUSTORE_SERVICE_TOKEN")
                    .any { !environment[it].isNullOrBlank() }) {
                RuStorePushConfig(required("RUSTORE_PROJECT_ID"), required("RUSTORE_SERVICE_TOKEN"))
            } else null
            val apnsSettings = listOf("APNS_TEAM_ID", "APNS_KEY_ID", "APNS_PRIVATE_KEY_PEM", "APNS_TOPIC", "APNS_ENVIRONMENT")
            val apnsPush = if (apnsSettings.any { !environment[it].isNullOrBlank() }) {
                ApnsPushConfig(
                    teamId = required("APNS_TEAM_ID"),
                    keyId = required("APNS_KEY_ID"),
                    privateKeyPem = required("APNS_PRIVATE_KEY_PEM"),
                    topic = required("APNS_TOPIC"),
                    environment = when (required("APNS_ENVIRONMENT")) {
                        "sandbox" -> ApnsEnvironment.SANDBOX
                        "production" -> ApnsEnvironment.PRODUCTION
                        else -> throw IllegalArgumentException("APNS_ENVIRONMENT must be sandbox or production")
                    },
                )
            } else null
            return ServerConfig(
                databaseUrl = databaseUrl,
                databaseUser = required("DATABASE_USER"),
                databasePassword = required("DATABASE_PASSWORD"),
                jwtSecret = required("JWT_SECRET"),
                jwtTtl = Duration.ofSeconds(ttlSeconds),
                refreshTtl = Duration.ofSeconds(refreshTtlSeconds),
                appEnvironment = appEnvironment,
                draftPrivacyEnabled = draftPrivacyEnabled,
                publicBaseUrl = publicBaseUrl,
                serverHost = environment["SERVER_HOST"]?.takeIf { it.isNotBlank() } ?: "127.0.0.1",
                migrationUser = environment["MIGRATION_DATABASE_USER"]?.takeIf { it.isNotBlank() },
                migrationPassword = environment["MIGRATION_DATABASE_PASSWORD"]?.takeIf { it.isNotBlank() },
                databaseMaxPoolSize = intSetting("DATABASE_MAX_POOL_SIZE", 5),
                databaseConnectionTimeoutMs = longSetting("DATABASE_CONNECTION_TIMEOUT_MS", 5_000),
                databaseStatementTimeoutMs = longSetting("DATABASE_STATEMENT_TIMEOUT_MS", 5_000),
                databaseLockTimeoutMs = longSetting("DATABASE_LOCK_TIMEOUT_MS", 1_000),
                pushTokenEncryptionKeyBase64 = environment["PUSH_TOKEN_ENCRYPTION_KEY_BASE64"]?.takeIf { it.isNotBlank() },
                dadataApiKey = environment["DADATA_API_KEY"]?.takeIf { it.isNotBlank() },
                avatarObjectStorage = avatarObjectStorage,
                ruStorePush = ruStorePush,
                apnsPush = apnsPush,
                privacyPolicyPublication = privacyPolicyPublication,
                databasePoolJmxEnabled = databasePoolJmxEnabled,
                dadataEnabled = dadataEnabled,
            )
        }
    }
}
