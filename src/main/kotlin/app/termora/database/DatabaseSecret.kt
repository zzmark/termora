package app.termora.database

import app.termora.ApplicationScope
import app.termora.masterpassword.DbSecret
import app.termora.masterpassword.MasterPasswordService
import app.termora.masterpassword.MasterPasswordUnlockDialog
import org.apache.commons.lang3.StringUtils
import org.jetbrains.exposed.v1.jdbc.Database
import java.util.concurrent.FutureTask
import javax.swing.SwingUtilities
import kotlin.system.exitProcess

internal class DatabaseSecret(database: Database) {

    companion object {
        fun getInstance(database: Database): DatabaseSecret {
            return ApplicationScope.forApplicationScope()
                .getOrCreate(DatabaseSecret::class) { DatabaseSecret(database) }
        }

        fun getInstance(): DatabaseSecret {
            return ApplicationScope.forApplicationScope().get(DatabaseSecret::class)
        }
    }

    @Volatile
    var password: String = StringUtils.EMPTY
        private set

    @Volatile
    var salt: String = StringUtils.EMPTY
        private set

    init {
        // 读取或解锁 aes-secret。
        // tb_unsafe_setting 表由 DatabaseManager.init 在新建库时（isExists.not()）
        // 先行 SchemaUtils.create(UnsafeSettingEntity) 创建；此处的 UnsafeSettingRepository
        // 读取/写入均基于该表，保证 init 顺序安全。
        loadOrUnlockSecret(database)
    }

    /**
     * 启动解锁写回入口：把 [MasterPasswordService] 解密出的 [DbSecret] 写入内存。
     *
     * 仅在主密码 / ssh-key 解锁成功后调用（init 流程）。`password`/`salt` 的
     * 真正 setter 保持 private，集中由本方法赋值，避免散落多处直接写。
     */
    internal fun setDecryptedSecret(secret: DbSecret) {
        password = secret.password
        salt = secret.salt
    }

    /**
     * 启动密钥解析：委托给 [MasterPasswordService.resolveStartupSecret] 读取单一快照。
     *
     * 加密保管库存在时（含旧版 v0 与开关中断残留场景），在 EDT 弹出模态 [MasterPasswordUnlockDialog]
     * 解锁并写回内存；未启用主密码时直接恢复或原子生成明文密钥。
     */
    private fun loadOrUnlockSecret(database: Database) {
        val service = MasterPasswordService.forDatabase(database)
        val secret = service.resolveStartupSecret { vault ->
            // EDT 安全性：本 init 由 DatabaseManager.init 在主线程（非 EDT）调用，
            // 而 unlock() 内部 `isVisible = true` 是模态阻塞——模态 setVisible 必须
            // 在 EDT 上执行，否则在 Linux/macOS 上可能 NPE 或卡死，用户被锁死且无后门。
            // 保管库在主线程预加载/迁移，且后续传给弹窗的只有内存态 vault 与 service（不触发 DatabaseManager.getInstance()，
            // 避免重入 ApplicationScope.getOrCreate 导致死锁/递归）。
            val future = FutureTask<DbSecret?> { MasterPasswordUnlockDialog(null, service, vault).unlock() }
            SwingUtilities.invokeAndWait(future)
            future.get()
        } ?: exitProcess(1)
        setDecryptedSecret(secret)
    }

}
