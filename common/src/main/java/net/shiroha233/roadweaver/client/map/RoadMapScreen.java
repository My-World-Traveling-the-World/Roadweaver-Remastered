/* 文件职责：显示道路与结构，处理地图操作和分阶段快照加载。 */
package net.shiroha233.roadweaver.client.map;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.client.map.data.ClientMapNotes;
import net.shiroha233.roadweaver.client.map.data.MapFilterState;
import net.shiroha233.roadweaver.client.map.data.MapMarkersVisible;
import net.shiroha233.roadweaver.client.map.data.MapSnapshotCache;
import net.shiroha233.roadweaver.client.map.data.MapSnapshotStore;
import net.shiroha233.roadweaver.client.map.interaction.MapInteraction;
import net.shiroha233.roadweaver.client.map.render.MapDockAction;
import net.shiroha233.roadweaver.client.map.render.MapDockRenderer;
import net.shiroha233.roadweaver.client.map.render.MapLegendRenderer;
import net.shiroha233.roadweaver.client.map.render.MapOverlayRenderer;
import net.shiroha233.roadweaver.client.map.render.MapRenderers;
import net.shiroha233.roadweaver.client.map.render.MapStatusRenderer;
import net.shiroha233.roadweaver.client.map.render.RenderUtils;
import net.shiroha233.roadweaver.client.map.ui.ContextMenu;
import net.shiroha233.roadweaver.client.map.ui.MapWorkspacePanel;
import net.shiroha233.roadweaver.client.map.ui.Rect;
import net.shiroha233.roadweaver.client.map.ui.RouteBuildConfirmScreen;
import net.shiroha233.roadweaver.client.network.ClientNetBridge;
import net.shiroha233.roadweaver.client.route.editor.RouteEditorBridge;
import net.shiroha233.roadweaver.client.route.editor.RouteMapRenderer;
import net.shiroha233.roadweaver.client.route.editor.RouteMapRenderer.Tool;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.map.search.MapSearchResult;
import net.shiroha233.roadweaver.map.search.MapStructureSearchService;
import net.shiroha233.roadweaver.map.snapshot.MapLoadPhase;
import net.shiroha233.roadweaver.map.snapshot.MapSnapshot;
import net.shiroha233.roadweaver.map.snapshot.MapSnapshotPatch;
import net.shiroha233.roadweaver.planning.terrain.TerrainSamplingSessionSnapshot;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;

import org.lwjgl.glfw.GLFW;

/** 协调地图分层绘制、面板和手绘路线输入，以及可见范围内的快照请求。 */
public class RoadMapScreen extends Screen implements MapInputHandler.Callbacks {

    private static final Component DIALOG_ALIAS_TITLE = Component.translatable("gui.roadweaver.map.dialog.alias_title");

    // 数据
    private MapSnapshot snapshot = MapSnapshot.empty();
    private ResourceLocation currentDimensionId;
    private MapSnapshotStore snapshotStore = new MapSnapshotStore();
    private MapLoadSession loadSession;

    // 组件
    private final MapState state = new MapState();
    private final MapView view = new MapView();
    private final MapInputHandler inputHandler;
    private final ContextMenu contextMenu = new ContextMenu();
    private final MapWorkspacePanel workspacePanel = new MapWorkspacePanel();
    private final MapFilterState filterState = new MapFilterState();
    private final XaeroMapBackgroundRenderer xaeroBackground = new XaeroMapBackgroundRenderer();
    private final MapTerrainBackground terrainBackground;

    /** 手绘多点路线独立于 MapState 管理的两端点连线。 */
    private final RouteEditorBridge routeEditor = new RouteEditorBridge(this.view);

    // 工具条绘制与点击命中共用尺寸。
    private static final int TOOLBAR_X = 8;
    private static final int TOOLBAR_BUTTON_W = 46;
    private static final int TOOLBAR_HEIGHT = 20;
    /** 点击时使用最近一帧工具条的实际纵坐标。 */
    private int toolbarY = -1;

    private MapDockRenderer.DockLayout dockLayout;
    private EditBox searchBox;
    /** 搜索控制器负责防抖、请求超时与本地别名合并。 */
    private final MapSearchController search = new MapSearchController(
            request -> ClientNetBridge.requestSearch(
                    request.seq(), request.dimensionId(), request.query()),
            query -> ClientMapNotes.searchAliases(query, MapStructureSearchService.MAX_RESULTS),
            MapStructureSearchService.MAX_RESULTS);
    // 只保留当前可见快照的折线档位，地图平移不再逐站抽点。
    private final MapRenderers.RoadPolylineCache roadPolylineCache = new MapRenderers.RoadPolylineCache();
    private MapSnapshot filteredSnapshot;
    private int filteredSnapshotRevision = -1;
    private MapSnapshot filteredSnapshotSource;
    private Rect mapBounds = new Rect(0, 0, 0, 0);

    public RoadMapScreen() {
        this(MapTerrainBackground.NONE);
    }

    public RoadMapScreen(MapTerrainBackground terrainBackground) {
        super(Component.translatable("gui.roadweaver.map.title"));
        this.terrainBackground = terrainBackground;
        this.inputHandler = new MapInputHandler(state, view, this);
    }

    // ========== 生命周期 ==========

    @Override
    protected void init() {
        super.init();
        searchBox = new EditBox(this.font, 0, 0, 1, 18,
                Component.translatable("gui.roadweaver.map.panel.search.input"));
        searchBox.setMaxLength(MapStructureSearchService.MAX_QUERY_LENGTH);
        searchBox.setBordered(false);
        searchBox.setTextColor(MapTheme.PANEL_TEXT);
        searchBox.setTextColorUneditable(MapTheme.PANEL_MUTED);
        searchBox.setHint(Component.translatable("gui.roadweaver.map.panel.search.hint"));
        searchBox.setValue(search.query());
        searchBox.setResponder(value -> search.onQueryChanged(value, System.currentTimeMillis()));
        if (!hasMapOpenPermission()) {
            denyMapAccessAndClose();
            return;
        }
        MapSnapshotCache.cancelClear();
        Minecraft mc = this.minecraft;
        if (mc != null && mc.level != null) {
            currentDimensionId = mc.level.dimension().location();
            snapshotStore = MapSnapshotCache.store(currentDimensionId);
            this.snapshot = snapshotStore.snapshot();
        }
        mapBounds = new Rect(0, 0, width, height);
        inputHandler.updateLayout(mapBounds.x(), mapBounds.y(), mapBounds.width(), mapBounds.height(), 0);

        // 运行时按地图状态和负载策略决定是否暂停粗采样。
        net.shiroha233.roadweaver.runtime.RuntimeLoadPolicy.setMapScreenOpen(true);

        view.resetFromSnapshot(snapshot);

        if (mc != null && mc.player != null) {
            view.calibrateInitialToPlayer(mc, mapBounds.width(), mapBounds.height(), MapTheme.GRID_TARGET_PX);
        }
        onRequestView();
    }

    @Override
    public void removed() {
        super.removed();
        // 与 init 成对，关闭时解除地图占用标记。
        net.shiroha233.roadweaver.runtime.RuntimeLoadPolicy.setMapScreenOpen(false);
        xaeroBackground.reset();
        terrainBackground.reset();
        loadSession = null;
        MapSnapshotCache.putStoreSnapshot(currentDimensionId, snapshotStore);
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    @Override
    public void tick() {
        super.tick();
        if (minecraft == null || minecraft.getSingleplayerServer() != null) return;
        long now = System.currentTimeMillis();
        if (snapshotStore.retryIncompletePatch(now) || (loadSession != null && loadSession.needsRetry(now))) onRequestView();
    }

    // ========== 渲染 ==========

    @Override
    public void render(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
        view.lockAspect(mapBounds.width(), mapBounds.height());
        TerrainSamplingSessionSnapshot samplingSession = MapScreenQueries.terrainSamplingSession(minecraft);
        search.tick(System.currentTimeMillis(), currentDimensionId);
        MapSnapshot visibleSnapshot = visibleSnapshot();
        dockLayout = MapDockRenderer.layout(width, height);
        int workspaceBottom = workspaceBottomLimit(dockLayout);
        workspacePanel.setMousePosition(mouseX, mouseY);

        RenderUtils canvas = new RenderUtils(g, mapBounds);
        g.fill(0, 0, width, height, MapTheme.COLOR_BACKGROUND);
        if (!terrainBackground.render(g, view, mapBounds.width(), mapBounds.height())) {
            xaeroBackground.render(canvas, minecraft, this, view, mouseX, mouseY, partialTick);
        }
        // 描边随地图裁切，提示覆盖在状态栏上，两者共用同一帧的命中结果。
        boolean showHover = !contextMenu.isOpen() && !dockLayout.contains(mouseX, mouseY)
                && !workspacePanel.contains(mouseX, mouseY, width, height, workspaceBottom);
        BlockPos hovered = showHover
                ? MapInteraction.hoveredStructure(inputHandler, visibleSnapshot, mouseX, mouseY) : null;
        g.enableScissor(mapBounds.x(), mapBounds.y(), mapBounds.right(), mapBounds.bottom());
        try {
            renderMapLayers(canvas, visibleSnapshot, hovered, mouseX, mouseY);
        } finally {
            g.disableScissor();
        }

        if (routeEditor.isActive()) renderRouteControls(g);
        int statusRight = workspacePanel.leftEdge(width, height, workspaceBottom);
        if (!workspacePanel.isOpen()) {
            MapLegendRenderer.render(g, font, width, visibleSnapshot);
        }
        MapStatusRenderer.render(g, font, width, statusRight, loadSession, samplingSession);
        if (showHover) {
            MapInteraction.renderHoverTooltip(canvas, font, visibleSnapshot, view, hovered, mouseX, mouseY);
        }
        if (state.isZoomDebounceReady()) {
            state.clearZoomDebounce();
            onRequestView();
        }

        // 侧栏需要完整快照才能列出当前被隐藏的结构类型。
        workspacePanel.render(g, font, width, height, workspaceBottom, snapshot, filterState, search);
        renderSearchBox(g, mouseX, mouseY, partialTick);
        MapDockRenderer.render(g, font, dockLayout, mouseX, mouseY,
                activeDockActions(), EnumSet.noneOf(MapDockAction.class));
        contextMenu.render(g, font, mouseX, mouseY, width, height);
    }

    private void renderMapLayers(RenderUtils canvas, MapSnapshot visible, BlockPos hovered, int mouseX, int mouseY) {
        MapRenderers.renderGrid(canvas, font, view);
        int thickness = computeThickness();
        MapRenderers.renderRoadPolylines(canvas, view, roadPolylineCache, visible.roadPolylines(), thickness);
        MapRenderers.renderStructures(canvas, font, view, visible, MapLayoutMetrics.pointSize(thickness));

        // 保护缺口只保留状态。已有实际折线时，隐藏已完成道路的端点直线。
        List<StructureConnection> lines = new ArrayList<>(visible.connections());
        boolean hasRoads = !visible.roadPolylines().isEmpty();
        lines.removeIf(c -> c.status() == ConnectionStatus.PROTECTED_GAP
                || (hasRoads && c.status() == ConnectionStatus.COMPLETED));
        if (routeEditor.isActive()) {
            routeEditor.updateLayout(mapBounds.x(), mapBounds.y(), 0);
            // 点击和拖动使用本帧实际画出的控制点像素。
            routeEditor.updateScreenPoints(RouteMapRenderer.render(
                    canvas, routeEditor.state(), view, true, mouseX, mouseY));
        }
        MapRenderers.renderConnections(canvas, view, lines, Math.max(1, thickness - 1));
        MapOverlayRenderer.renderManualModePreview(canvas, visible, view, inputHandler, state, mouseX, mouseY, thickness);
        MapInteraction.renderHoverHighlight(canvas, view, hovered);
        MapOverlayRenderer.renderPlayer(canvas, minecraft, inputHandler, view);
    }

    private void renderRouteControls(GuiGraphics g) {
        // 与底部工具栏留出 8 像素间隔，避免点击被下方按钮优先截获。
        toolbarY = Math.max(8, dockLayout.bounds().y() - 8 - TOOLBAR_HEIGHT);
        RouteMapRenderer.renderToolbar(g, routeEditor.state(), TOOLBAR_X, toolbarY, TOOLBAR_BUTTON_W, TOOLBAR_HEIGHT);
        RouteMapRenderer.renderStatus(g, routeEditor.state(), 8, 8);
        RouteMapRenderer.renderHeightInput(g, routeEditor.state(), width / 2, height / 2);
    }

    private EnumSet<MapDockAction> activeDockActions() {
        EnumSet<MapDockAction> activeActions = EnumSet.noneOf(MapDockAction.class);
        if (workspacePanel.isTab(MapWorkspacePanel.Tab.SEARCH)) activeActions.add(MapDockAction.SEARCH);
        if (workspacePanel.isTab(MapWorkspacePanel.Tab.FILTER)) activeActions.add(MapDockAction.FILTER);
        if (loadSession != null) activeActions.add(MapDockAction.REFRESH);
        if (state.isManualMode()) activeActions.add(MapDockAction.MANUAL_CONNECT);
        if (state.isDeleteConnectionMode()) activeActions.add(MapDockAction.DELETE_CONNECTION);
        if (routeEditor.isActive()) activeActions.add(MapDockAction.ROUTE_EDIT);
        if (MapMarkersVisible.enabled()) activeActions.add(MapDockAction.TOGGLE_MARKERS);
        return activeActions;
    }

    // ========== 输入处理 ==========

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        // 选中手绘点时，滚轮调高优先于地图缩放。
        if (routeEditor.isActive() && routeEditor.onScroll(scrollY)) {
            return true;
        }
        dockLayout = MapDockRenderer.layout(this.width, this.height);
        int workspaceBottom = workspaceBottomLimit(dockLayout);
        if (dockLayout.contains(mouseX, mouseY)) return true;
        if (workspacePanel.contains(mouseX, mouseY, this.width, this.height, workspaceBottom)) {
            workspacePanel.scroll(scrollY);
            return true;
        }
        return inputHandler.mouseScrolled(mouseX, mouseY, scrollY)
               || super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (contextMenu.isOpen() && contextMenu.mouseClicked(mouseX, mouseY, button)) return true;

        dockLayout = MapDockRenderer.layout(this.width, this.height);
        int workspaceBottom = workspaceBottomLimit(dockLayout);
        MapDockAction dockAction = dockLayout.hit(mouseX, mouseY);
        if (button == 0 && dockAction != null) {
            handleDockAction(dockAction);
            return true;
        }

        MapSnapshot visibleSnapshot = visibleSnapshot();
        if (workspacePanel.contains(mouseX, mouseY, this.width, this.height, workspaceBottom)) {
            MapWorkspacePanel.Hit hit = workspacePanel.hit(
                    mouseX, mouseY, this.width, this.height, workspaceBottom,
                    snapshot, filterState, search.results());
            handleWorkspaceHit(hit, mouseX, mouseY, button);
            return true;
        }

        if (workspacePanel.isOpen()) {
            workspacePanel.close();
            if (searchBox != null) searchBox.setFocused(false);
        }

        // 手绘模式先处理工具条和控制点，避免选点时同时打开结构详情。
        if (button == 0 && routeEditor.isActive()) {
            if (clickRouteToolbar(mouseX, mouseY)) return true;
            if (routeEditor.onLeftClick(mouseX, mouseY, mapBounds.width(), mapBounds.height())) return true;
        }

        boolean openDetails = button == 0 && !state.isEndpointEditMode();
        if (button == 1 || openDetails) {
            BlockPos target = MapInteraction.hoveredStructure(inputHandler, visibleSnapshot, mouseX, mouseY);
            if (target != null) {
                if (openDetails) workspacePanel.openDetails(target);
                else openContextMenuFor(target, (int) mouseX, (int) mouseY);
                return true;
            }
        }

        return inputHandler.mouseClicked(mouseX, mouseY, button, visibleSnapshot)
               || super.mouseClicked(mouseX, mouseY, button);
    }

    private boolean clickRouteToolbar(double mouseX, double mouseY) {
        if (toolbarY < 0) return false;
        var kinds = net.shiroha233.roadweaver.route.RouteKind.values();
        for (int i = 0; i < kinds.length; i++) {
            int x = TOOLBAR_X + i * (TOOLBAR_BUTTON_W + 4);
            if (mouseX >= x && mouseX <= x + TOOLBAR_BUTTON_W
                    && mouseY >= toolbarY && mouseY <= toolbarY + TOOLBAR_HEIGHT) {
                routeEditor.state().setCurrentKind(kinds[i]);
                return true;
            }
        }

        if (Tool.BUILD.bounds(TOOLBAR_X, toolbarY, TOOLBAR_BUTTON_W, TOOLBAR_HEIGHT).contains(mouseX, mouseY)) {
            RouteBuildConfirmScreen.request(minecraft, this, () -> routeEditor.state().route(),
                    () -> routeEditor.state().submitForBuild());
            return true;
        }
        if (Tool.NEW.bounds(TOOLBAR_X, toolbarY, TOOLBAR_BUTTON_W, TOOLBAR_HEIGHT).contains(mouseX, mouseY)) {
            routeEditor.state().newRoute();
            return true;
        }
        if (Tool.DELETE.bounds(TOOLBAR_X, toolbarY, TOOLBAR_BUTTON_W, TOOLBAR_HEIGHT).contains(mouseX, mouseY)) {
            routeEditor.state().deleteCurrent();
            return true;
        }
        if (Tool.REOPEN.bounds(TOOLBAR_X, toolbarY, TOOLBAR_BUTTON_W, TOOLBAR_HEIGHT).contains(mouseX, mouseY)) {
            routeEditor.state().reopenForEdit();
            return true;
        }
        if (Tool.HUD.bounds(TOOLBAR_X, toolbarY, TOOLBAR_BUTTON_W, TOOLBAR_HEIGHT).contains(mouseX, mouseY)) {
            RouteMapRenderer.toggleHud();
            return true;
        }
        // 预加载失败或中止时才显示重试按钮，隐藏时点击交给地图。
        if (RouteMapRenderer.retryButtonVisible()
                && Tool.RETRY.bounds(TOOLBAR_X, toolbarY, TOOLBAR_BUTTON_W, TOOLBAR_HEIGHT).contains(mouseX, mouseY)) {
            MapPreloadRetry.retryFailed(minecraft);
            return true;
        }
        return false;
    }

    @Override
    public boolean mouseDragged(double mouseX, double mouseY, int button, double dragX, double dragY) {
        // 命中控制点时移动该点，拖动空白处时平移地图。
        if (routeEditor.isActive() && routeEditor.onDrag(mouseX, mouseY, mapBounds.width(), mapBounds.height())) {
            return true;
        }
        return inputHandler.mouseDragged(mouseX, mouseY, button, dragX, dragY)
               || super.mouseDragged(mouseX, mouseY, button, dragX, dragY);
    }

    @Override
    public boolean mouseReleased(double mouseX, double mouseY, int button) {
        if (routeEditor.isActive() && routeEditor.onRelease(mouseX, mouseY, button)) {
            return true;
        }
        return inputHandler.mouseReleased(mouseX, mouseY, button)
               || super.mouseReleased(mouseX, mouseY, button);
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        // 搜索框获得焦点时独占键盘，避免输入文本误触手绘快捷键。
        boolean searchFocused = workspacePanel.isTab(MapWorkspacePanel.Tab.SEARCH)
                && searchBox != null && searchBox.isFocused();
        if (!searchFocused && routeEditor.isActive()
                && routeEditor.onKey(keyCode, scanCode, modifiers)) {
            return true;
        }
        if (searchFocused) {
            if (keyCode == GLFW.GLFW_KEY_ENTER || keyCode == GLFW.GLFW_KEY_KP_ENTER) {
                search.submitNow(System.currentTimeMillis(), currentDimensionId);
                return true;
            }
            if (keyCode == GLFW.GLFW_KEY_ESCAPE) {
                searchBox.setFocused(false);
                workspacePanel.close();
                return true;
            }
            searchBox.keyPressed(keyCode, scanCode, modifiers);
            return true;
        }
        if (keyCode == GLFW.GLFW_KEY_ESCAPE && workspacePanel.isOpen()) {
            workspacePanel.close();
            return true;
        }
        return inputHandler.keyPressed(keyCode, scanCode, modifiers, this.minecraft)
               || super.keyPressed(keyCode, scanCode, modifiers);
    }

    @Override
    public boolean charTyped(char codePoint, int modifiers) {
        if (workspacePanel.isTab(MapWorkspacePanel.Tab.SEARCH)
                && searchBox != null
                && searchBox.isFocused()
                && searchBox.charTyped(codePoint, modifiers)) {
            return true;
        }
        return super.charTyped(codePoint, modifiers);
    }

    private void handleDockAction(MapDockAction action) {
        switch (action) {
            case SEARCH -> {
                if (workspacePanel.isTab(MapWorkspacePanel.Tab.SEARCH)) {
                    workspacePanel.close();
                    if (searchBox != null) searchBox.setFocused(false);
                } else {
                    workspacePanel.openSearch();
                    if (searchBox != null) searchBox.setFocused(true);
                }
            }
            case FILTER -> {
                if (workspacePanel.isTab(MapWorkspacePanel.Tab.FILTER)) {
                    workspacePanel.close();
                } else {
                    workspacePanel.openFilter();
                }
                if (searchBox != null) searchBox.setFocused(false);
            }
            case REFRESH -> refreshCurrentView();
            case MANUAL_CONNECT -> {
                state.toggleManualMode();
                workspacePanel.close();
                if (searchBox != null) searchBox.setFocused(false);
            }
            case DELETE_CONNECTION -> {
                state.toggleDeleteConnectionMode();
                workspacePanel.close();
                if (searchBox != null) searchBox.setFocused(false);
            }
            case ROUTE_EDIT -> {
                // 手绘和端点编辑都会消费左键，进入手绘时关闭两种端点操作。
                if (routeEditor.isActive()) {
                    routeEditor.exit();
                } else {
                    state.setManualMode(false);
                    state.setDeleteConnectionMode(false);
                    routeEditor.enter();
                }
                workspacePanel.close();
                if (searchBox != null) searchBox.setFocused(false);
            }
            case TOGGLE_MARKERS -> {
                MapMarkersVisible.toggle();
                invalidateFilteredSnapshot();
            }
            case CONFIG -> onOpenConfig();
            case CLOSE -> onCloseScreen();
        }
    }

    private void handleWorkspaceHit(MapWorkspacePanel.Hit hit,
                                    double mouseX,
                                    double mouseY,
                                    int button) {
        if (button != 0 || hit == null) return;
        switch (hit.kind()) {
            case CLOSE -> {
                workspacePanel.close();
                if (searchBox != null) searchBox.setFocused(false);
            }
            case SEARCH_TAB -> {
                workspacePanel.openSearch();
                if (searchBox != null) searchBox.setFocused(true);
            }
            case FILTER_TAB -> {
                workspacePanel.openFilter();
                if (searchBox != null) searchBox.setFocused(false);
            }
            case DETAILS_TAB -> {
                if (workspacePanel.selectedStructure() != null) {
                    workspacePanel.openDetails(workspacePanel.selectedStructure());
                }
                if (searchBox != null) searchBox.setFocused(false);
            }
            case SEARCH_FIELD -> {
                if (searchBox != null) searchBox.mouseClicked(mouseX, mouseY, button);
            }
            case SEARCH_RESULT -> selectSearchResult((MapSearchResult) hit.value());
            case STATUS_FILTER -> {
                filterState.toggleStatus((ConnectionStatus) hit.value());
                invalidateFilteredSnapshot();
            }
            case SOURCE_FILTER -> {
                filterState.toggleSource((net.shiroha233.roadweaver.map.search.MapStructureSource) hit.value());
                invalidateFilteredSnapshot();
            }
            case TYPE_FILTER -> {
                filterState.toggleType((String) hit.value(), filterState.availableTypes(snapshot));
                invalidateFilteredSnapshot();
            }
            case RESET_FILTER -> {
                filterState.reset();
                invalidateFilteredSnapshot();
            }
            case DETAIL_TELEPORT -> {
                if (hit.value() instanceof BlockPos pos) onTeleportTo(pos);
            }
            case DETAIL_ALIAS -> {
                if (hit.value() instanceof BlockPos pos) MapScreenDialogs.openAliasEditor(this.minecraft, this, pos, DIALOG_ALIAS_TITLE);
            }
            case DETAIL_NOTE -> {
                if (hit.value() instanceof BlockPos pos) MapScreenDialogs.openNoteEditor(this.minecraft, this, pos);
            }
            case NONE -> {
            }
        }
    }

    private void renderSearchBox(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        if (!workspacePanel.isTab(MapWorkspacePanel.Tab.SEARCH) || searchBox == null) return;
        var rect = workspacePanel.searchField();
        if (rect == null) return;
        MapDockRenderer.fillRounded(graphics, rect.x(), rect.y(), rect.width(), rect.height(), 5, MapTheme.PANEL_CONTROL_BG);
        searchBox.setX(rect.x() + 6);
        searchBox.setY(rect.y() + 1);
        searchBox.setWidth(Math.max(20, rect.width() - 12));
        searchBox.render(graphics, mouseX, mouseY, partialTick);
    }

    private void selectSearchResult(MapSearchResult result) {
        if (result == null) return;
        BlockPos pos = result.pos();
        view.centerOn(pos.getX(), pos.getZ(), mapBounds.width(), mapBounds.height());
        workspacePanel.openDetails(pos);
        if (searchBox != null) searchBox.setFocused(false);
        onRequestView();
    }

    private void refreshCurrentView() {
        var rect = MapViewportController.currentRequestRect(view);
        for (MapLoadPhase phase : MapLoadPhase.values()) {
            snapshotStore.clearRect(phase, rect);
        }
        snapshot = snapshotStore.snapshot();
        invalidateFilteredSnapshot();
        MapSnapshotCache.put(currentDimensionId, snapshot);
        loadSession = null;
        onRequestView();
    }

    private MapSnapshot visibleSnapshot() {
        if (filteredSnapshot == null
                || filteredSnapshotSource != snapshot
                || filteredSnapshotRevision != filterState.revision()) {
            filteredSnapshot = filterState.apply(snapshot, MapMarkersVisible.enabled());
            filteredSnapshotSource = snapshot;
            filteredSnapshotRevision = filterState.revision();
        }
        return filteredSnapshot;
    }

    private void invalidateFilteredSnapshot() {
        filteredSnapshot = null;
        filteredSnapshotSource = null;
        filteredSnapshotRevision = -1;
    }

    @Override
    public void onCloseScreen() {
        this.onClose();
    }

    @Override
    public void onOpenConfig() {
        if (this.minecraft == null) return;
        var p = this.minecraft.player;
        if (p != null && this.minecraft.getSingleplayerServer() == null) {
            // 多人游戏：配置修改应限制为 OP（服务端权限等级 2+）
            if (!p.hasPermissions(2)) {
                p.displayClientMessage(Component.translatable("gui.roadweaver.map.config.denied"), true);
                return;
            }
        }
        try {
            Screen next = net.shiroha233.roadweaver.client.ConfigScreenFactory.createConfigScreen(this);
            if (next != null) {
                this.minecraft.setScreen(next);
            }
        } catch (Throwable ignored) {}
    }

    @Override
    public void onRequestView() {
        if (!hasMapOpenPermission()) {
            denyMapAccessAndClose();
            return;
        }

        Minecraft mc = this.minecraft;
        if (mc == null) return;

        var requestRect = MapViewportController.currentRequestRect(view);
        currentDimensionId = MapViewportController.syncDimensionAndRestoreCache(mc, currentDimensionId, cached -> {
            snapshotStore = MapSnapshotCache.store(mc.level.dimension().location());
            this.snapshot = snapshotStore.snapshot();
        });

        ResourceLocation did = (mc.level != null) ? mc.level.dimension().location() : currentDimensionId;
        if (did == null) {
            did = ResourceLocation.fromNamespaceAndPath("minecraft", "overworld");
        }
        if (currentDimensionId == null || !did.equals(currentDimensionId)) {
            snapshotStore = MapSnapshotCache.store(did);
            snapshot = snapshotStore.snapshot();
        }
        currentDimensionId = did;

        var structureRects = MapViewportController.prioritizeMissingRects(
                requestRect, snapshotStore.loadedRects(MapLoadPhase.STRUCTURES));
        var roadRects = MapViewportController.prioritizeMissingRects(
                requestRect, snapshotStore.loadedRects(MapLoadPhase.ROADS));
        var connectionRects = MapViewportController.prioritizeMissingRects(
                requestRect, snapshotStore.loadedRects(MapLoadPhase.CONNECTIONS));
        List<MapLoadSession.ResponseRequest> requests;
        if (!structureRects.isEmpty()) {
            requests = MapLoadSession.ResponseRequest.fromRects(structureRects, List.of(), List.of());
        } else if (!roadRects.isEmpty()) {
            requests = MapLoadSession.ResponseRequest.fromRects(List.of(), roadRects, List.of());
        } else if (!connectionRects.isEmpty()) {
            requests = MapLoadSession.ResponseRequest.fromRects(List.of(), List.of(), connectionRects);
        } else {
            loadSession = null;
            snapshot = snapshotStore.snapshot();
            MapSnapshotCache.put(did, snapshot);
            return;
        }

        int requestSeq = state.incrementAndGetRequestSeq();
        loadSession = new MapLoadSession(requestSeq, did, requests);
        ServerLevel singleplayerLevel = MapViewportController.resolveSingleplayerLevel(mc);
        if (singleplayerLevel != null && did.equals(singleplayerLevel.dimension().location())) {
            scheduleSingleplayerSnapshotLoad(mc, singleplayerLevel, requestSeq, requests);
        } else {
            dispatchRemoteSnapshotLoad(requestSeq, did, requests);
        }
    }

    @Override
    public void onTeleportTo(BlockPos pos) {
        ClientNetBridge.requestTeleport(pos.getX(), pos.getY(), pos.getZ());
    }

    @Override
    public void onManualConnect(BlockPos a, BlockPos b) {
        ClientNetBridge.requestManualConnect(a.getX(), a.getZ(), b.getX(), b.getZ());
    }

    @Override
    public void onDeleteConnection(BlockPos a, BlockPos b) {
        ClientNetBridge.requestDeleteConnection(a.getX(), a.getZ(), b.getX(), b.getZ());
    }

    @Override
    public void onCenterToPlayer() {
        if (this.minecraft == null || this.minecraft.player == null) return;
        view.calibrateInitialToPlayer(this.minecraft, mapBounds.width(), mapBounds.height(), MapTheme.GRID_TARGET_PX);
        onRequestView();
    }

    @Override
    public void onCenterToSpawn() {
        Minecraft mc = this.minecraft;
        if (mc == null) return;

        BlockPos spawn = MapScreenQueries.resolveSpawn(mc);
        if (spawn == null) return;

        view.centerOn(spawn.getX(), spawn.getZ(), mapBounds.width(), mapBounds.height());
        onRequestView();
    }

    public void acceptPatch(ResourceLocation dimensionId, MapSnapshotPatch patch) {
        if (dimensionId == null || patch == null) return;
        if (currentDimensionId != null && !dimensionId.equals(currentDimensionId)) return;
        snapshotStore.apply(patch);
        this.snapshot = snapshotStore.snapshot();
        MapSnapshotCache.put(dimensionId, this.snapshot);
    }

    /** 作废当前请求号，已在途的旧道路快照返回后不能盖掉新缺口。 */
    public void acceptRoadsChanged(ResourceLocation dimensionId) {
        if (!dimensionId.equals(currentDimensionId)) {
            MapSnapshotCache.clearRoadLayer(dimensionId);
            return;
        }
        snapshotStore.clearRoadLayer();
        this.snapshot = snapshotStore.snapshot();
        MapSnapshotCache.put(dimensionId, this.snapshot);
        loadSession = null;
        onRequestView();
    }

    public void acceptSearchResults(int requestSeq,
                                    ResourceLocation dimensionId,
                                    boolean success,
                                    List<MapSearchResult> serverResults) {
        search.acceptResults(requestSeq, dimensionId, currentDimensionId, success, serverResults);
    }

    public void acceptSnapshotFragment(int requestSeq, ResourceLocation dimensionId, MapLoadPhase phase,
                                       int responseIndex, MapSnapshotPatch.Part part) {
        if (loadSession == null) return;
        var complete = loadSession.assemble(requestSeq, dimensionId, phase, responseIndex, part);
        if (complete != null) acceptSnapshotPart(requestSeq, dimensionId, phase, responseIndex, complete);
    }

    public void acceptSnapshotPart(int requestSeq,
                                   ResourceLocation dimensionId,
                                   MapLoadPhase phase,
                                   int responseIndex,
                                   MapSnapshot snapshot) {
        if (dimensionId == null || snapshot == null) return;
        if (requestSeq != state.getCurrentRequestSeq()) return;
        if (currentDimensionId != null && !dimensionId.equals(currentDimensionId)) return;
        if (loadSession == null || !loadSession.accepts(requestSeq, dimensionId)) return;

        if (!loadSession.markReceived(phase, responseIndex, snapshot)) return;
        snapshotStore.merge(phase, loadSession.requestAt(responseIndex).rect(), snapshot);
        this.snapshot = snapshotStore.snapshot();
        MapSnapshotCache.put(dimensionId, this.snapshot);
        if (loadSession.isComplete()) {
            loadSession = null;
            onRequestView();
        }
    }

    private void scheduleSingleplayerSnapshotLoad(Minecraft mc,
                                                  ServerLevel level,
                                                  int requestSeq,
                                                  List<MapLoadSession.ResponseRequest> requests) {
        MapSnapshotLoading.scheduleSingleplayer(mc, level, requestSeq, requests, this::acceptSnapshotPart);
    }

    private void dispatchRemoteSnapshotLoad(int requestSeq,
                                            ResourceLocation dimensionId,
                                            List<MapLoadSession.ResponseRequest> requests) {
        MapSnapshotLoading.dispatchRemote(requestSeq, dimensionId, requests);
    }

    // ========== 辅助方法 ==========

    private static int workspaceBottomLimit(MapDockRenderer.DockLayout layout) {
        return MapLayoutMetrics.workspaceBottomLimit(layout.bounds().y());
    }

    private int computeThickness() {
        double ppb = Math.min(view.pxPerBlockX(mapBounds.width()), view.pxPerBlockZ(mapBounds.height()));
        return MapLayoutMetrics.thickness(ppb);
    }

    private void openContextMenuFor(BlockPos target, int x, int y) {
        MapScreenDialogs.openContextMenu(contextMenu, x, y,
                () -> onTeleportTo(target),
                () -> MapScreenDialogs.openAliasEditor(this.minecraft, this, target, DIALOG_ALIAS_TITLE),
                () -> MapScreenDialogs.openNoteEditor(this.minecraft, this, target));
    }

    private boolean hasMapOpenPermission() {
        return MapOpenPermission.allows(this.minecraft);
    }

    private void denyMapAccessAndClose() {
        MapOpenPermission.denyAndClose(this.minecraft, this::onClose);
    }
}
