package app.termora.account

import app.termora.ApplicationScope
import app.termora.database.OwnerType
import org.apache.commons.lang3.StringUtils
import java.security.PrivateKey
import java.security.PublicKey

/**
 * 本地单机账户状态提供者（已移除上游云端账号登录与同步服务）。
 */
class AccountManager private constructor() {
    companion object {
        fun getInstance(): AccountManager {
            return ApplicationScope.forApplicationScope()
                .getOrCreate(AccountManager::class) { AccountManager() }
        }

        fun isLocally(id: String): Boolean {
            return StringUtils.isBlank(id) || id == "0"
        }
    }

    private val account = locally()

    fun getAccount() = account
    fun getAccountId() = account.id
    fun getServer() = account.server
    fun getEmail() = account.email
    fun getSubscriptions() = account.subscriptions
    fun getTeams() = account.teams
    fun getSecretKey() = account.secretKey
    fun getPublicKey() = account.publicKey
    fun getPrivateKey() = account.privateKey
    fun isSigned() = false
    fun isLocally() = account.isLocally
    fun getLastSynchronizationOn() = 0L
    fun getAccessToken() = account.accessToken
    fun getRefreshToken() = account.refreshToken
    fun getOwnerIds() = setOf(getAccountId())

    fun getOwners(): Set<AccountOwner> {
        return setOf(AccountOwner(getAccountId(), getEmail(), OwnerType.User, StringUtils.EMPTY))
    }

    fun isFreePlan(): Boolean = true

    fun getSubscription(): Subscription {
        return Subscription(id = "0", plan = SubscriptionPlan.Free.name, startAt = 0, endAt = 0)
    }

    private fun locally(): Account {
        return Account(
            id = "0",
            server = "locally",
            email = "locally",
            teams = emptyList(),
            subscriptions = emptyList(),
            secretKey = byteArrayOf(),
            accessToken = StringUtils.EMPTY,
            refreshToken = StringUtils.EMPTY,
            publicKey = object : PublicKey {
                override fun getAlgorithm(): String? = null
                override fun getFormat(): String? = null
                override fun getEncoded(): ByteArray? = null
            },
            privateKey = object : PrivateKey {
                override fun getAlgorithm(): String? = null
                override fun getFormat(): String? = null
                override fun getEncoded(): ByteArray? = null
            },
        )
    }
}
