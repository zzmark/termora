package app.termora.masterpassword

/**
 * 槽位操作的「取消 / 提交」互斥门：
 * - 一旦 [cancel] 生效，[tryBeginCommit] 必定返回 false，后台线程不得再写库；
 * - 一旦 [tryBeginCommit] 成功，[cancel] 返回 false（取消过晚），界面应等待结果而不是显示「已取消」。
 *
 * 用于消除「检查取消态」与「写库」之间的竞态：用户恰好在两步之间点击取消时，
 * 不会出现界面显示已取消、数据库却已写入新槽位（甚至改动默认槽位）的情况。
 */
class SlotOperationGate {
    private val lock = Any()
    private var cancelled = false
    private var committing = false

    fun isCancelled(): Boolean = synchronized(lock) { cancelled }

    /** @return true 表示取消生效；false 表示已开始提交，取消无效 */
    fun cancel(): Boolean = synchronized(lock) {
        if (committing) return false
        cancelled = true
        true
    }

    /** @return true 表示可以提交（此后取消无效）；false 表示已取消，调用方必须放弃写库 */
    fun tryBeginCommit(): Boolean = synchronized(lock) {
        if (cancelled) return false
        committing = true
        true
    }
}
