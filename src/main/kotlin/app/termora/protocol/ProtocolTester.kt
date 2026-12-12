package app.termora.protocol

/**
 * 协议
 */
interface ProtocolTester {

    /**
     * 测试连通性，有问题抛异常
     */
    fun testConnection(requester: ProtocolTestRequest) {}

    /**
     * 执行测试连接，返回在 EDT 上展示结果的回调；返回 null 时由调用方弹出默认成功提示。
     */
    fun testConnectionReport(requester: ProtocolTestRequest): (() -> Unit)? {
        testConnection(requester)
        return null
    }

    /**
     * 是否可以测试连接
     */
    fun canTestConnection(requester: ProtocolTestRequest): Boolean = false

}