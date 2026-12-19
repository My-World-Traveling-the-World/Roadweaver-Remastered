/* 文件职责：将地图投影、控制点拾取和拖动事件接入路线编辑器。 */
package net.shiroha233.roadweaver.client.route.editor;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;
import net.shiroha233.roadweaver.client.map.MapView;
import net.shiroha233.roadweaver.route.PlayerRoute;
import org.jetbrains.annotations.Nullable;

/** 控制点按下后可拖动位置，空白处拖动则平移地图。 */
public final class RouteEditorBridge {

    private final RouteEditorState state = new RouteEditorState();

    /** 上一次渲染算出的控制点屏幕坐标（命中检测要用）。 */
    private List<Integer> lastScreenXY = List.of();

    /** 上一次渲染时地图的布局参数（命中检测与坐标换算要用）。 */
    private int mapX, mapY, innerPad;

    private final MapView view;
    private CompletableFuture<BlockPos> pointPick;

    public RouteEditorBridge(MapView view) {
        this.view = view;
    }

    public RouteEditorState state() {
        return state;
    }

    /**
     * 回填地图布局。
     *
     * <p><b>⚠️ 必须与渲染时的取值完全一致</b>，否则「看到的位置」和
     * 「点到的位置」会错位。目前调用方传的是 {@code (0, 0, 0)}，
     * 与 {@code RoadMapScreen.render} 里
     * {@code view.toScreenX(v, 0, 0, contentW)} 的 {@code mapX=0, innerPad=0} 一致。
     *
     * <p>如果将来地图加了内边距，这里与渲染侧必须同时改。</p>
     */
    public void updateLayout(int mapX, int mapY, int innerPad) {
        this.mapX = mapX;
        this.mapY = mapY;
        this.innerPad = innerPad;
    }

    /** 每次渲染后由屏幕回填控制点屏幕坐标。 */
    public void updateScreenPoints(List<Integer> screenXY) {
        this.lastScreenXY = screenXY == null ? List.of() : screenXY;
    }

    // ─────────────────── 屏幕 → 世界 ───────────────────

    /**
     * 将鼠标位置还原为控制点。斜视地图优先拾取已有瓦片，未知处沿用当前参考高度。
     * 俯视地图读取已加载地形，缺样时延续上一控制点的高度。
     *
     * @return 无有效视口时返回空值
     */
    @Nullable
    public BlockPos screenToBlock(double mouseX, double mouseY, int mapW, int mapH) {
        if (view == null) {
            return null;
        }
        int contentW = mapW - innerPad * 2;
        int contentH = mapH - innerPad * 2;
        if (contentW <= 0 || contentH <= 0) {
            return null;
        }
        if (view.projection().oblique()) {
            pointPick = view.pick(mouseX, mouseY, mapX, mapY, innerPad, contentW, contentH);
            BlockPos picked = pointPick.getNow(null);
            if (picked != null) return picked;
            var route = state.route();
            double y = route != null && !route.isEmpty() ? route.point(route.pointCount() - 1).pos().getY() : view.referenceY();
            return BlockPos.containing(view.worldAt(mouseX, mouseY, y, mapX, mapY, innerPad, contentW, contentH));
        }
        var world = view.worldAt(mouseX, mouseY, view.referenceY(), mapX, mapY, innerPad, contentW, contentH);
        int bx = (int) Math.round(world.x);
        int bz = (int) Math.round(world.z);

        // ① 真实地形采样
        Integer ground = sampleGroundY(bx, bz);
        if (ground != null) {
            return new BlockPos(bx, ground, bz);
        }
        // ② 延续上一个控制点的高度
        var route = state.route();
        if (route != null && !route.isEmpty()) {
            return new BlockPos(bx, route.point(route.pointCount() - 1).pos().getY(), bz);
        }
        // ③ 兜底
        return new BlockPos(bx, 64, bz);
    }

    /** 客户端只接收含树叶的高度图，从该列顶部向下跳过树冠，避免触发整块高度图重算。 */
    @Nullable
    static Integer sampleGroundY(int x, int z) {
        var level = Minecraft.getInstance().level;
        if (level == null || !Level.OVERWORLD.equals(level.dimension())) return null;
        var chunk = level.getChunkSource().getChunkNow(x >> 4, z >> 4);
        if (chunk == null) return null;
        int y = chunk.getHeight(Heightmap.Types.MOTION_BLOCKING, x & 15, z & 15);
        var column = new BlockPos.MutableBlockPos(x, y, z);
        var ground = Heightmap.Types.MOTION_BLOCKING_NO_LEAVES.isOpaque();
        while (y >= level.getMinBuildHeight() && !ground.test(chunk.getBlockState(column))) {
            column.setY(--y);
        }
        return y + 1;
    }

    /** 只在客户端线程增减；关闭地图后旧请求不占新编辑器的额度。 */
    private int pendingSnaps;
    private static final int MAX_PENDING_SNAP = 8;

    /** 控制点不可变。玩家改高、挪点、替换路线或提交后，迟到的高度都应丢弃。 */
    void applyGroundY(PlayerRoute original, int index, int groundY) {
        var route = state.route();
        if (route == null || !route.isEditable() || !route.id().equals(original.id())
                || index >= route.pointCount() || route.point(index) != original.point(index)
                || route.point(index).pos().getY() == groundY) return;
        state.setPointY(index, groundY);
    }

    /** 视距外的单机控制点交给服务端异步补高，客户端只接收最终高度。 */
    void snapNewPointToGround(int index) {
        var route = state.route();
        if (route == null || index < 0 || index >= route.pointCount()) return;
        var pos = route.point(index).pos();
        int x = pos.getX(), z = pos.getZ();
        Integer ground = sampleGroundY(x, z);
        if (ground != null) {
            applyGroundY(route, index, ground);
            return;
        }
        var mc = Minecraft.getInstance();
        var server = mc.getSingleplayerServer();
        var level = mc.level;
        if (server == null || level == null || !Level.OVERWORLD.equals(level.dimension())
                || pendingSnaps >= MAX_PENDING_SNAP) return;
        pendingSnaps++;
        CompletableFuture.supplyAsync(() -> server.overworld().getChunkSource()
                        .getChunkFuture(x >> 4, z >> 4, ChunkStatus.FULL, true), server)
                .thenCompose(request -> request)
                .thenApplyAsync(result -> {
                    var chunk = result.orElse(null);
                    return chunk == null ? null : chunk.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x & 15, z & 15) + 1;
                }, server)
                .whenCompleteAsync((y, failure) -> {
                    pendingSnaps--;
                    if (failure == null && y != null && mc.level == level && mc.getSingleplayerServer() == server) {
                        applyGroundY(route, index, y);
                    }
                }, mc::execute);
    }

    /** 已知瓦片异步返回时只补正仍未被玩家修改的同一个控制点。未知区域保留原高度平面。 */
    private void snapPickedPoint(int index) {
        PlayerRoute original = state.route();
        var mc = Minecraft.getInstance();
        var level = mc.level;
        var screen = mc.screen;
        pointPick.thenAcceptAsync(position -> {
            if (mc.level != level || mc.screen != screen) return;
            if (position != null) applyPickedPosition(original, index, position);
            else if (mc.player != null) mc.player.displayClientMessage(net.minecraft.network.chat.Component
                    .translatable("gui.roadweaver.map.terrain_approximate"), true);
        }, mc::execute);
    }

    void applyPickedPosition(PlayerRoute original, int index, BlockPos position) {
        var route = state.route();
        if (original == null || route == null || !route.isEditable() || !route.id().equals(original.id())
                || index < 0 || index >= route.pointCount() || route.point(index) != original.point(index)
                || route.point(index).pos().equals(position)) return;
        RouteEditorSession.get().update(route.replacePoint(index, route.point(index).withPos(position)));
    }

    // ─────────────────── 命中检测 ───────────────────

    /**
     * 鼠标是否命中某个控制点。
     *
     * @return 命中的点下标；没命中返回 -1
     */
    public int hitTestPoint(double mouseX, double mouseY) {
        int n = lastScreenXY.size() / 2;
        if (n == 0) {
            return -1;
        }
        java.util.List<Integer> xs = new java.util.ArrayList<>(n);
        java.util.List<Integer> ys = new java.util.ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            xs.add(lastScreenXY.get(i * 2));
            ys.add(lastScreenXY.get(i * 2 + 1));
        }
        return state.hitTestPoint(xs, ys, mouseX, mouseY);
    }

    /**
     * 鼠标是否命中某段的中点（用于插入控制点）。
     *
     * @return 命中的段下标；没命中返回 -1
     */
    public int hitTestSegment(double mouseX, double mouseY) {
        int n = lastScreenXY.size() / 2;
        if (n < 2) {
            return -1;
        }
        java.util.List<Integer> xs = new java.util.ArrayList<>(n);
        java.util.List<Integer> ys = new java.util.ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            xs.add(lastScreenXY.get(i * 2));
            ys.add(lastScreenXY.get(i * 2 + 1));
        }
        return state.hitTestSegmentMidpoint(xs, ys, mouseX, mouseY);
    }

    // ─────────────────── 左键点击 ───────────────────

    /**
     * 左键按下（在编辑模式下由屏幕调用）。
     *
     * <h2>处理顺序</h2>
     * <ol>
     *   <li>命中控制点 → 选中它，进入「拖动挪点」状态</li>
     *   <li>命中段中点 → 在该段插入一个新控制点</li>
     *   <li>空白处 → 放一个新控制点（追加到末尾）</li>
     * </ol>
     * 注意：空白处**放点**而不是开始平移 —— 平移由拖动时的
     * {@link #beginDrag} 决定（按下这一下先记录，真正移动了才平移）。
     *
     * @return true 表示已消费该事件（屏幕不应再走原有逻辑）
     */
    public boolean onLeftClick(double mouseX, double mouseY, int mapW, int mapH) {
        if (!state.isActive()) {
            return false;
        }

        // ══════════ ★ 修饰符闸：没有 Ctrl 就完全放行给地图 ══════════
        //
        // 原先空白处**总是**放点并消费事件，导致：
        //   · 想拖动地图 → 每按一下都在放新点 → 地图永远收不到拖动
        //   · 想滚轮缩放 → 只要选中过点就被调高度占用 → 缩放失效
        // 玩家反馈：「地图无法拖动了 缩放也是」。
        //
        // 现在的语义（用户确认）：
        //   不按 Ctrl → 左键完全是地图的（拖动平移）
        //   按住 Ctrl → 左键才是编辑器的（放点 / 选中点）
        //
        // 这样编辑模式下地图仍然是一张正常地图，不会误操作。
        if (!isEditModifierHeld()) {
            return false;
        }

        int hit = hitTestPoint(mouseX, mouseY);
        if (hit >= 0) {
            state.selectPoint(hit);
            // 记录按下位置；是否变成拖动由 mouseDragged 决定
            state.beginDrag(hit, mouseX, mouseY);
            return true;
        }

        BlockPos world = screenToBlock(mouseX, mouseY, mapW, mapH);
        if (world == null) return false;

        // 双击段中点 → 插入点；否则空白处追加一个点
        int seg = hitTestSegment(mouseX, mouseY);
        int newIndex;
        if (seg >= 0) {
            newIndex = state.insertPointAfter(seg, world);
        } else {
            newIndex = state.appendPoint(world);
        }
        // ★ UX-13：新点若落在「已生成但未加载」的区块上，异步补正为真实地表高度
        if (view.projection().oblique()) snapPickedPoint(newIndex);
        else snapNewPointToGround(newIndex);
        // **保留选中**，不再 clearSelection()。
        //
        // 原先这里清掉选中，导致玩家放完点必须**再点一次**那个点才能
        // 调高度/滚轮 —— 手感割裂。而 appendPoint/insertPointAfter 内部
        // 已经把选中设成新点了，正好承接「放完点立刻调」的自然流程。
        //
        // 不进入拖动模式（避免按下就误拖）：dragMode 保持 NONE，
        // 由 mouseDragged 的 isDragging() 判断自然放行给地图平移。
        state.cancelDrag();
        return true;
    }

    /**
     * 「编辑修饰符」当前是否按住。
     *
     * <p>委托给 {@link RouteKeys#isEditModifierHeld()} —— 地图与世界内
     * **共用同一个判定**，避免两边不一致（用户要求两处都要 Ctrl）。</p>
     */
    private static boolean isEditModifierHeld() {
        return RouteKeys.isEditModifierHeld();
    }

    // ─────────────────── 拖动 ───────────────────

    /**
     * 拖动中。若当前在「挪点」，把点移到鼠标对应的世界坐标；否则放行给平移地图。
     *
     * @return true 表示已消费（屏幕不应再走平移逻辑）
     */
    public boolean onDrag(double mouseX, double mouseY, int mapW, int mapH) {
        if (!state.isActive() || !state.isDragging()) {
            return false;
        }
        // 拖动中途松开 Ctrl → 立刻转成地图平移（手感上等于"放手了"）
        if (!isEditModifierHeld()) {
            state.cancelDrag();
            return false;
        }
        if (!state.isDraggingPoint()) {
            // 交给地图自己做平移
            state.consumeDragDeltaX(mouseX);
            state.consumeDragDeltaY(mouseY);
            return false;
        }

        var draggingRoute = state.route();
        int draggingIndex = state.dragPointIndex();
        BlockPos world = null;
        if (draggingRoute != null && draggingIndex >= 0 && draggingIndex < draggingRoute.pointCount()) {
            int y = draggingRoute.point(draggingIndex).pos().getY();
            var point = view.worldAt(mouseX, mouseY, y, mapX, mapY, innerPad,
                    mapW - innerPad * 2, mapH - innerPad * 2);
            world = view.projection().oblique() ? BlockPos.containing(point)
                    : new BlockPos((int) Math.round(point.x), y, (int) Math.round(point.z));
        }
        if (world != null && state.dragPointIndex() >= 0) {
            int idx = state.dragPointIndex();
            var route = state.route();
            if (route != null && idx >= 0 && idx < route.pointCount()) {
                BlockPos cur = route.point(idx).pos();
                // 只有确实会改变位置时才惰性记录撤销点。
                // 单纯点击选中（或拖动但鼠标没跨格）不污染撤销栈。
                if (cur.getX() != world.getX() || cur.getZ() != world.getZ()) {
                    state.recordIfMoved();
                    state.movePointXZ(idx, world.getX(), world.getZ());
                }
            }
        }
        state.consumeDragDeltaX(mouseX);
        state.consumeDragDeltaY(mouseY);
        return true;
    }

    /** 松开鼠标。 */
    public boolean onRelease(double mouseX, double mouseY, int button) {
        if (!state.isDragging()) {
            return false;
        }
        boolean wasPoint = state.isDraggingPoint();
        state.endDrag();
        return wasPoint;
    }

    // ─────────────────── 滚轮 ───────────────────

    /**
     * 滚轮：**按住 Ctrl 且有选中点**时调高度，否则放行给地图缩放。
     *
     * <p>★ 原来只要「有选中点」就调高度，结果玩家选中过一次点之后
     * **地图再也缩放不了**（玩家反馈：「缩放也是」）。现在加 Ctrl 闸：
     * 不按 Ctrl 时滚轮永远是地图的缩放。</p>
     *
     * @return true 表示已消费
     */
    public boolean onScroll(double delta) {
        if (!state.isActive() || !state.hasSelection()) {
            return false;
        }
        // 没有 Ctrl → 是地图缩放，不消费
        if (!isEditModifierHeld()) {
            return false;
        }
        int idx = state.selectedPointIndex();
        var route = state.route();
        if (route == null || idx < 0 || idx >= route.pointCount()) {
            return false;
        }
        // 滚轮是连续操作且**没有结束事件**：用时间窗自动分组，
        // 连滚归为一次撤销点，停顿后重新滚算新的一次。
        state.recordAutoGroupedUndo();
        int y = route.point(idx).pos().getY();
        int step = delta > 0 ? 1 : -1;
        // 加速键统一走 RouteKeys.isBoostHeld()（可绑定，默认左 Shift）。
        // 原来这里读的是 mc.options.keyShift（原版潜行）——
        // 玩家改潜行键后会连带影响这里的加速，语义上不该如此。
        if (RouteKeys.isBoostHeld()) {
            step *= RouteKeys.BOOST_MULTIPLIER;
        }
        state.setPointY(idx, y + step);
        return true;
    }

    // ─────────────────── 键盘 ───────────────────

    /**
     * 地图按键分两类处理，文本输入框使用原始键码保持数字、退格和回车语义，编辑动作使用RouteKeys绑定。
     * <p>按键回调以matches匹配本次事件。</p>
     * @param keyCode   GLFW 键码
     * @param scanCode  GLFW 扫描码（{@code matches} 需要）
     * @param modifiers 修饰键位掩码
     * @return true 表示已消费
     */
    public boolean onKey(int keyCode, int scanCode, int modifiers) {
        if (!state.isActive()) {
            return false;
        }

        // ── 高度输入框打开时：文本语义，看原始 keyCode ──
        if (state.isHeightInputOpen()) {
            if (keyCode == org.lwjgl.glfw.GLFW.GLFW_KEY_ENTER
                    || keyCode == org.lwjgl.glfw.GLFW.GLFW_KEY_KP_ENTER) {
                state.commitHeightInput();
                return true;
            }
            if (keyCode == org.lwjgl.glfw.GLFW.GLFW_KEY_ESCAPE) {
                state.closeHeightInput();
                return true;
            }
            if (keyCode == org.lwjgl.glfw.GLFW.GLFW_KEY_BACKSPACE) {
                state.backspaceHeightInput();
                return true;
            }
            // 数字键：GLFW 的 0-9 是连续的 48..57
            if (keyCode >= org.lwjgl.glfw.GLFW.GLFW_KEY_0
                    && keyCode <= org.lwjgl.glfw.GLFW.GLFW_KEY_9) {
                state.appendHeightInputChar((char) ('0' + (keyCode - org.lwjgl.glfw.GLFW.GLFW_KEY_0)));
                return true;
            }
            if (keyCode == org.lwjgl.glfw.GLFW.GLFW_KEY_MINUS) {
                state.appendHeightInputChar('-');
                return true;
            }
            return true;    // 输入框打开时吞掉其它按键
        }

        // ── 编辑动作键：走玩家配置的绑定 ──

        // 撤销**不再要求 Ctrl**。
        //
        // 原先写的是「走绑定 && 必须按住 Ctrl」，于是玩家把 UNDO 绑到
        // 非字符键（如 F3）后仍需按 Ctrl+F3 —— 与「设置界面里绑什么就是什么」
        // 的直觉不符。而且 KeyMapping 本身已经不与原版冲突
        // （默认 Z 与原版无绑定冲突，真冲突了原版也会在设置里标红）。
        //
        // 注意：地图界面是 Screen，按键会先到 Screen；这里已经没有「打字」
        // 场景（高度输入框在上面那个分支里已经吞掉了），所以不需要 Ctrl 区分。
        if (matches(RouteKeys.UNDO, keyCode, scanCode)) {
            state.undo();
            return true;
        }
        // Ctrl+<撤销键> 之外：Ctrl+Y 重做（Y 没有独立绑定，重做是次要功能）
        if (keyCode == org.lwjgl.glfw.GLFW.GLFW_KEY_Y
                && (modifiers & org.lwjgl.glfw.GLFW.GLFW_MOD_CONTROL) != 0) {
            state.redo();
            return true;
        }
        // 删点 —— 用绑定
        if (matches(RouteKeys.DELETE_POINT, keyCode, scanCode)) {
            if (state.hasSelection()) {
                state.removePoint(state.selectedPointIndex());
                return true;
            }
            return false;
        }
        // 换类型 —— 用绑定
        if (matches(RouteKeys.CYCLE_KIND, keyCode, scanCode)) {
            state.cycleKind();
            return true;
        }
        // 输入高度 —— 用绑定（世界里调高用滚轮，这个键主要给地图界面用）
        if (matches(RouteKeys.OPEN_HEIGHT, keyCode, scanCode)) {
            if (state.hasSelection()) {
                state.openHeightInput();
                return true;
            }
            return false;
        }
        // ★ UX-11：中止预加载 —— **必须配合编辑修饰符**
        //   。
        //
        //   用 isEditModifierHeld() 而不是硬编码 Ctrl —— 修饰键本身是
        //   **可自定义绑定**，这样玩家改了修饰键这里也跟着变，
        //   与世界内那条路径（在 Ctrl 闸之后执行）语义一致。
        if (RouteKeys.isEditModifierHeld()
                && matches(RouteKeys.ABORT_PRELOAD, keyCode, scanCode)) {
            var srv = net.shiroha233.roadweaver.client.route.editor.RouteEditorSession
                    .get().serverLevelOrNull();
            var r = state.route();
            if (srv != null && r != null && r.id() != null) {
                net.shiroha233.roadweaver.route.RoutePreloadStatus.requestStop(srv, r.id());
            }
            return true;
        }
        // 端点标记开关**已改为地图底部 Dock 按钮** ——
        //   用户明确「这里下方不是有一排按钮么加个格外的按钮就行，不用绑定键盘了」。
        //   所以这里**不再**处理键盘（原 Ctrl+M 已移除），入口只在 Dock。
        return false;
    }

    /**
     * 这次按键是不是某个绑定。
     *
     * <p>{@code KeyMapping.matches(keyCode, scanCode)} 是原版给 Screen
     * 场景用的匹配方法 —— 它同时比键码与扫描码，且正确处理鼠标键绑定。</p>
     */
    private static boolean matches(net.minecraft.client.KeyMapping mapping, int keyCode, int scanCode) {
        if (mapping == null) {
            return false;
        }
        try {
            return mapping.matches(keyCode, scanCode);
        } catch (RuntimeException e) {
            return false;
        }
    }

    // ─────────────────── 模式切换 ───────────────────

    /** 进入编辑模式（若还没路线则新建）。 */
    public void enter() {
        state.activate();
        // 必须同时重置世界内编辑器的状态。
        //
        // 地图的 enter() 原只做 state.activate()（= session.setActive(true)），
        // 而 ClientInit 判断「是否编辑中」用的就是 session.isActive()，
        // 于是关掉地图进世界后，RouteWorldEditor.selected 保留**上一次会话的旧值**。
        // 若它 >= 0：滚轮会去改一个当前根本没选中的点，
        // 并且 RouteScrollMixin 会 ci.cancel() 连带吞掉原版的切换快捷栏。
        RouteWorldRenderer.onEnterEditMode();
    }

    /** 退出编辑模式（保留路线）。 */
    public void exit() {
        state.deactivate();
        RouteWorldRenderer.onExitEditMode();
    }

    public boolean isActive() {
        return state.isActive();
    }
}
