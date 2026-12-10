/* 文件职责：定义共享 OpenCL 会话的粗采与维护提交类型。 */
package net.shiroha233.roadweaver.pathfinding.sampling.opencl;

/**
 * 共享设备会话的提交优先级。
 */
enum OpenCLSubmissionPriority {
    COARSE,
    MAINTENANCE
}
