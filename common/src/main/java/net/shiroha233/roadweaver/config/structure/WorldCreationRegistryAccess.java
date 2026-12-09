/* 文件职责：由创建世界界面的混入提供类型化注册表访问。 */
package net.shiroha233.roadweaver.config.structure;

import net.minecraft.core.RegistryAccess;

public interface WorldCreationRegistryAccess {
    RegistryAccess roadweaver$registries();
}
