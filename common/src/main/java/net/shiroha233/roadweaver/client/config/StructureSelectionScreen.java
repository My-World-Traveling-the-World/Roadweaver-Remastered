/* 文件职责：配置里的结构选择界面。 */
package net.shiroha233.roadweaver.client.config;

import dev.architectury.platform.Platform;
import net.minecraft.network.chat.Component;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.shiroha233.roadweaver.client.config.localization.ChineseRoadWeaverNames;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.structure.StructureDiscoveryService;
import net.shiroha233.roadweaver.config.structure.StructureEntry;
import net.shiroha233.roadweaver.config.structure.StructureSelectionConfig;
import net.shiroha233.roadweaver.config.structure.StructureTagEntry;

import java.util.*;

/**
 * 按模组、标签和路径目录选择参与规划的结构，关闭时保存配置。
 */
public class StructureSelectionScreen extends Screen {
    private static final int BASE_INDENT_TAG = 30;
    private static final int BASE_INDENT_ORPHAN = 10;
    private static final int HEADER_HEIGHT = 72;
    private static final int FOOTER_HEIGHT = 40;
    private static final int CONTENT_MARGIN = 8;
    private static final int MOD_LIST_WIDTH = 190;
    
    private final Screen parent;
    private StructureListWidget listWidget;
    private ModPickerListWidget modWidget;
    private EditBox searchBox;
    private String searchFilter = "";
    private String selectedModId;
    
    private final Set<String> expandedTags = new HashSet<>();
    private final Set<String> expandedPaths = new HashSet<>();

    public StructureSelectionScreen(Screen parent) {
        super(Component.translatable("config.roadweaver.structure_selection.title"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        searchBox = new EditBox(font, width / 2 - 100, 22, 200, 18,
                Component.translatable("config.roadweaver.structure_selection.search"));
        searchBox.setHint(Component.translatable("config.roadweaver.structure_selection.search.hint"));
        searchBox.setResponder(text -> {
            searchFilter = text.toLowerCase(Locale.ROOT);
            rebuildList();
        });
        addRenderableWidget(searchBox);

        int listTop = HEADER_HEIGHT;
        int listBottom = height - FOOTER_HEIGHT;
        int listHeight = listBottom - listTop;
        int modWidth = Math.min(MOD_LIST_WIDTH, Math.max(150, width / 3));
        int detailLeft = CONTENT_MARGIN + modWidth + CONTENT_MARGIN;
        int detailWidth = Math.max(180, width - detailLeft - CONTENT_MARGIN);

        modWidget = new ModPickerListWidget(minecraft, modWidth, listHeight, listTop);
        modWidget.setLeftPos(CONTENT_MARGIN);
        addRenderableWidget(modWidget);

        listWidget = new StructureListWidget(minecraft, detailWidth, listHeight, listTop);
        listWidget.setLeftPos(detailLeft);
        addRenderableWidget(listWidget);
        searchBox.setValue(searchFilter);
        rebuildList();

        int buttonY = height - 28;
        int buttonWidth = 80;
        int spacing = 5;
        int totalWidth = buttonWidth * 4 + spacing * 3;
        int startX = (width - totalWidth) / 2;

        addRenderableWidget(Button.builder(
                Component.translatable("config.roadweaver.structure_selection.select_all"),
                btn -> {
                    StructureSelectionConfig.get().enableAll();
                    rebuildList();
                })
                .pos(startX, buttonY).size(buttonWidth, 20).build());

        addRenderableWidget(Button.builder(
                Component.translatable("config.roadweaver.structure_selection.deselect_all"),
                btn -> {
                    StructureSelectionConfig.get().clearAll();
                    rebuildList();
                })
                .pos(startX + buttonWidth + spacing, buttonY).size(buttonWidth, 20).build());

        addRenderableWidget(Button.builder(
                Component.translatable("config.roadweaver.structure_selection.default"),
                btn -> {
                    StructureSelectionConfig.get().clearAll();
                    StructureSelectionConfig.get().enableDefaultVillages();
                    rebuildList();
                })
                .pos(startX + (buttonWidth + spacing) * 2, buttonY).size(buttonWidth, 20).build());

        addRenderableWidget(Button.builder(
                Component.translatable("gui.done"),
                btn -> onClose())
                .pos(startX + (buttonWidth + spacing) * 3, buttonY).size(buttonWidth, 20).build());
    }

    private void rebuildList() {
        if (listWidget == null || modWidget == null) return;
        modWidget.clearEntries();
        listWidget.clearEntries();

        var result = StructureDiscoveryService.getResult();
        List<ModGroup> visible = result == null ? List.of() : visibleGroups(result);
        if (visible.isEmpty()) {
            var noData = Component.translatable("config.roadweaver.structure_selection.no_data");
            modWidget.doAddEntry(new ModPickerListWidget.ModEntry(modWidget, "", noData,
                    0, 0, false, false, false, ignored -> {}, ignored -> {}));
            listWidget.doAddEntry(new StructureListWidget.MessageEntry(listWidget, noData));
            return;
        }

        var selected = visible.stream().filter(group -> group.id().equals(selectedModId))
                .findFirst().orElse(visible.getFirst());
        selectedModId = selected.id();
        var config = StructureSelectionConfig.get();
        for (var group : visible) addModEntry(group, config);
        rebuildSelectedModDetails(selected, config);
    }

    /** 标签可包含其他模组的结构。标签归属和模组全选范围分别按各自的命名空间统计。 */
    private record ModGroup(String id, String name, List<StructureTagEntry> tags, List<StructureEntry> structures) {
        private int priority() {
            return switch (id) {
                case "minecraft" -> 0;
                case "roadweaver" -> 1;
                default -> 2;
            };
        }
    }

    private ModGroup newGroup(String modId) {
        return new ModGroup(modId, getModDisplayName(modId), new ArrayList<>(), new ArrayList<>());
    }

    private List<ModGroup> visibleGroups(StructureDiscoveryService.DiscoveryResult result) {
        Map<String, ModGroup> groups = new HashMap<>();
        for (var tag : result.tags()) {
            groups.computeIfAbsent(tag.namespace(), this::newGroup).tags().add(tag);
        }
        for (var structure : result.allStructures()) {
            groups.computeIfAbsent(structure.namespace(), this::newGroup).structures().add(structure);
        }
        return groups.values().stream()
                .filter(group -> matchesMod(group) || group.structures().stream().anyMatch(this::matchesStructure)
                        || group.tags().stream().anyMatch(this::matchesTag))
                .sorted(Comparator.comparingInt(ModGroup::priority)
                        .thenComparing(group -> group.name().toLowerCase(Locale.ROOT)).thenComparing(ModGroup::id))
                .toList();
    }

    private boolean matchesMod(ModGroup group) {
        return matchesFilter(group.name()) || matchesFilter(group.id());
    }

    private boolean matchesStructure(StructureEntry structure) {
        return matchesFilter(structure.displayName()) || matchesFilter(structure.id().toString());
    }

    private boolean matchesTag(StructureTagEntry tag) {
        return matchesFilter(ChineseRoadWeaverNames.tagDisplayName(tag)) || matchesFilter(tag.tagId().toString());
    }

    private void addModEntry(ModGroup group, StructureSelectionConfig config) {
        var ids = group.structures().stream().map(structure -> structure.id().toString()).toList();
        int enabled = enabledCount(ids, config);
        modWidget.doAddEntry(new ModPickerListWidget.ModEntry(
                modWidget, group.id(), Component.literal(group.name()), enabled, ids.size(),
                !ids.isEmpty() && enabled == ids.size(), enabled > 0 && enabled < ids.size(),
                group.id().equals(selectedModId), this::onModSelected, ignored -> toggleStructures(ids)));
    }

    private void rebuildSelectedModDetails(ModGroup group, StructureSelectionConfig config) {
        boolean modMatchesFilter = matchesMod(group);
        Set<String> addedStructures = new HashSet<>();
        List<StructureListWidget.Entry> entries = new ArrayList<>();
        group.tags().sort(Comparator.comparing(tag -> ChineseRoadWeaverNames.tagDisplayName(tag).toLowerCase(Locale.ROOT)));

        for (StructureTagEntry tag : group.tags()) {
            List<StructureEntry> visibleStructures = tag.structures();
            if (visibleStructures.isEmpty()) continue;
            // 匹配模组或标签名时展示全部子项，匹配单个结构时仅展开命中的路径。
            var matchingStructures = modMatchesFilter || matchesTag(tag) ? visibleStructures
                    : visibleStructures.stream().filter(this::matchesStructure).toList();
            if (matchingStructures.isEmpty()) continue;

            boolean isTagEnabled = config.isTagEnabled(tag.tagId().toString());
            boolean isExpanded = !searchFilter.isEmpty() || expandedTags.contains(tag.tagId().toString());
            int tagSelectedCount = 0;
            for (StructureEntry structure : visibleStructures) {
                if (config.isStructureEnabled(structure.id().toString())) tagSelectedCount++;
            }
            // 标签开关可与单项排除并存，计数按实际启用的结构计算。
            boolean tagAllEnabled = isTagEnabled || tagSelectedCount == visibleStructures.size();
            boolean tagPartialEnabled = !tagAllEnabled && tagSelectedCount > 0;
            entries.add(new StructureListWidget.TagEntry(
                    listWidget, tag, tagAllEnabled, tagPartialEnabled, tagSelectedCount,
                    visibleStructures.size(), isExpanded, this::onTagToggle, this::onTagExpandToggle));

            if (isExpanded) {
                addPathNodeEntries(entries, StructurePathNode.buildTree(matchingStructures, tag.namespace()), config,
                        BASE_INDENT_TAG);
            }
            for (StructureEntry structure : visibleStructures) {
                addedStructures.add(structure.id().toString());
            }
        }

        List<StructureEntry> orphanStructures = new ArrayList<>();
        for (StructureEntry structure : group.structures()) {
            if (addedStructures.contains(structure.id().toString())) continue;
            if (!modMatchesFilter && !matchesStructure(structure)) continue;
            orphanStructures.add(structure);
        }
        if (!orphanStructures.isEmpty()) {
            entries.add(new StructureListWidget.HeaderEntry(
                    listWidget, Component.translatable("config.roadweaver.structure_selection.other_structures")));
            addPathNodeEntries(entries, StructurePathNode.buildTree(orphanStructures, group.id()), config, BASE_INDENT_ORPHAN);
        }

        listWidget.doAddEntry(new StructureListWidget.HeaderEntry(
                listWidget, Component.literal(group.name() + " [" + group.id() + "]")));
        for (StructureListWidget.Entry entry : entries) {
            listWidget.doAddEntry(entry);
        }
    }

    private static int enabledCount(Collection<String> ids, StructureSelectionConfig config) {
        int count = 0;
        for (String id : ids) {
            if (config.isStructureEnabled(id)) count++;
        }
        return count;
    }

    private void toggleStructures(Collection<String> ids) {
        var config = StructureSelectionConfig.get();
        if (ids.stream().allMatch(config::isStructureEnabled)) ids.forEach(config::disableStructure);
        else ids.forEach(config::enableStructure);
        rebuildList();
    }

    private void addPathNodeEntries(List<StructureListWidget.Entry> entries,
                                    StructurePathNode node,
                                    StructureSelectionConfig config,
                                    int baseIndent) {
        boolean hasSearch = !searchFilter.isEmpty();

        for (StructurePathNode child : node.children()) {
            if (child.shouldShowAsFolder()) {
                boolean isExpanded = hasSearch || expandedPaths.contains(child.fullPath());

                Set<String> allIds = child.getAllStructureIds();
                int enabledCount = enabledCount(allIds, config);
                boolean allEnabled = enabledCount == allIds.size() && !allIds.isEmpty();
                boolean partialEnabled = enabledCount > 0 && enabledCount < allIds.size();

                entries.add(new StructureListWidget.PathFolderEntry(
                        listWidget, child, isExpanded, allEnabled, partialEnabled,
                        baseIndent, this::onPathExpandToggle, folder -> toggleStructures(folder.getAllStructureIds())
                ));

                if (!isExpanded) continue;
            }
            addPathNodeEntries(entries, child, config, baseIndent);
        }

        for (StructureEntry structure : node.structures()) {
            boolean isEnabled = config.isStructureEnabled(structure.id().toString());
            entries.add(new StructureListWidget.PathStructureEntry(
                    listWidget, structure, isEnabled, baseIndent, node.depth(),
                    this::onStructureToggle
            ));
        }
    }

    private void onPathExpandToggle(StructurePathNode pathNode) {
        String path = pathNode.fullPath();
        if (expandedPaths.contains(path)) {
            expandedPaths.remove(path);
        } else {
            expandedPaths.add(path);
        }
        rebuildList();
    }
    
    private boolean matchesFilter(String text) {
        if (searchFilter.isEmpty()) return true;
        return text.toLowerCase(Locale.ROOT).contains(searchFilter);
    }
    
    private void onModSelected(String modId) {
        if (modId == null || modId.isEmpty()) return;
        selectedModId = modId;
        rebuildList();
    }
    
    private String getModDisplayName(String modId) {
        if (modId == null || modId.isEmpty()) {
            return ChineseRoadWeaverNames.modName(modId, "unknown");
        }
        if ("minecraft".equals(modId)) {
            return ChineseRoadWeaverNames.modName(modId, "Minecraft");
        }
        if ("roadweaver".equals(modId)) {
            return ChineseRoadWeaverNames.modName(modId, "RoadWeaver");
        }
        return ChineseRoadWeaverNames.modName(modId, Platform.getOptionalMod(modId)
                .map(mod -> mod.getName())
                .orElse(modId));
    }

    private void onTagToggle(StructureTagEntry tag) {
        StructureSelectionConfig config = StructureSelectionConfig.get();
        config.toggleTag(tag.tagId().toString());
        rebuildList();
    }

    private void onTagExpandToggle(StructureTagEntry tag) {
        String tagId = tag.tagId().toString();
        if (expandedTags.contains(tagId)) {
            expandedTags.remove(tagId);
        } else {
            expandedTags.add(tagId);
        }
        rebuildList();
    }

    private void onStructureToggle(StructureEntry structure) {
        StructureSelectionConfig config = StructureSelectionConfig.get();
        config.toggleStructure(structure.id().toString());
        rebuildList();
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        this.renderBackground(graphics, mouseX, mouseY, partialTick);
        super.render(graphics, mouseX, mouseY, partialTick);
        graphics.drawCenteredString(font, title, width / 2, 8, 0xFFFFFF);
    }

    @Override
    public void onClose() {
        StructureSelectionConfig selection = StructureSelectionConfig.get();
        selection.save();

        List<String> whitelist = selection.toWhitelist();
        if (whitelist == null || whitelist.isEmpty()) {
            whitelist = List.of("#minecraft:village");
        }
        ConfigService.get().setStructureWhitelist(whitelist);
        ConfigService.get().setStructureBlacklist(selection.toBlacklist());
        ConfigService.save();
        minecraft.setScreen(parent);
    }

}
