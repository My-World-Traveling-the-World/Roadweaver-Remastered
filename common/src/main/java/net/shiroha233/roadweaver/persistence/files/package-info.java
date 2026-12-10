/* 文件职责：编解码道路文件，执行原子替换、读取重试与损坏隔离。 */
/** 处理文件格式、原子替换和损坏隔离。磁盘读取失败保留原件等待重试，已确认内容损坏才隔离重建。 */
package net.shiroha233.roadweaver.persistence.files;
