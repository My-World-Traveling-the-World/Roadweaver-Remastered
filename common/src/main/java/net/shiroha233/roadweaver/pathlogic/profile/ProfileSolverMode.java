/* 文件职责：选择旧版连续调坡流程或显式启用的 DP 流程。 */
package net.shiroha233.roadweaver.pathlogic.profile;

/** 默认沿用旧版成路流程，DP 通过现有属性显式选择。 */
public enum ProfileSolverMode {
    LEGACY,
    DP;

    public static final String PROPERTY = "roadweaver.profileSolver";

    public static ProfileSolverMode fromProperty() {
        return parse(System.getProperty(PROPERTY));
    }

    public static ProfileSolverMode parse(String raw) {
        if (raw != null && "dp".equalsIgnoreCase(raw.trim())) return DP;
        return LEGACY;
    }
}
