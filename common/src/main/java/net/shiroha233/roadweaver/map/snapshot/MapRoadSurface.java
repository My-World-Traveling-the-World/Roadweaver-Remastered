/* 文件职责：传递地图中心线的跨度类型与半格铺面高度。 */
package net.shiroha233.roadweaver.map.snapshot;

/** 编号同时用于网络传输，整格坐标另存，半格只占一位。 */
public enum MapRoadSurface {
    ROAD(Kind.ROAD, false), ROAD_HALF(Kind.ROAD, true),
    BRIDGE(Kind.BRIDGE, false), BRIDGE_HALF(Kind.BRIDGE, true),
    TUNNEL(Kind.TUNNEL, false), TUNNEL_HALF(Kind.TUNNEL, true);

    public enum Kind { ROAD, BRIDGE, TUNNEL }
    private static final MapRoadSurface[] WIRE = values();
    private final Kind kind;
    private final boolean half;

    MapRoadSurface(Kind kind, boolean half) {
        this.kind = kind;
        this.half = half;
    }

    public Kind kind() { return kind; }
    public double offset() { return half ? 0.5 : 0; }
    public int halfOffset() { return half ? 1 : 0; }
    public int wireId() { return ordinal(); }

    public static MapRoadSurface of(Kind kind, boolean half) {
        return WIRE[kind.ordinal() * 2 + (half ? 1 : 0)];
    }

    public static MapRoadSurface fromWire(int id) {
        if (id < 0 || id >= WIRE.length) throw new IllegalArgumentException("地图铺面编号无效");
        return WIRE[id];
    }
}
