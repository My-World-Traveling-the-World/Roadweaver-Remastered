/* 文件职责：按冻结道路复用施工只读跨度掩码，共用索引但保留各类型端点匹配语义。 */
package net.shiroha233.roadweaver.pathlogic.construction;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.*;
import net.shiroha233.roadweaver.util.WeakIdentityCache;

/** 不读世界；值只有位标志和计数，不反向持有道路，区块间不能修改共享掩码。 */
public final class ConstructionSpanMasks {
    private static final WeakIdentityCache<RoadData,Cached> CACHE=new WeakIdentityCache<>(128);
    private static final int PRESERVE=1,DIRECT=2,REUSE=4,GAP=8,TUNNEL=16,JUNCTION=32;
    private static final int SPAN_MASK_FALLBACK_TOLERANCE=4;
    private record Cached(int ramps,Masks masks) {}
    private ConstructionSpanMasks() {}
    /** 只留最近一个有效坡道宽度，热改往返不会为同一道路积累无界版本。 */
    public static Masks of(RoadData road, int rampSegments) {
        int ramps = Math.max(0, rampSegments);
        Cached cached = CACHE.get(road);
        if (cached != null && cached.ramps() == ramps) {
            return cached.masks();
        }
        // 与施工几何共用道路监视器，冷调用复查后只构建一次，不持全局缓存锁计算。
        synchronized (road) {
            cached = CACHE.get(road);
            if (cached != null && cached.ramps() == ramps) {
                return cached.masks();
            }
            var centers = road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
            Masks masks = build(centers, road, ramps);
            CACHE.put(road, new Cached(ramps, masks));
            return masks;
        }
    }
    public static Masks build(List<BlockPos> centers,RoadData road,int rampSegments) {
        return forSpans(centers, road == null ? List.of() : road.spans(), rampSegments);
    }

    /** 定稿前的桥涵分类与施工共用同一套站点定位和桥头保高规则。 */
    public static Masks forSpans(List<BlockPos> centers, List<RoadSpan> spans, int rampSegments) {
        byte[] flags=new byte[centers.size()];int unmatched=0;
        if(spans.isEmpty())return new Masks(flags,0);
        var indices = RoadSpanStationIndex.constructionMatch(centers);
        int ramps=Math.max(0,rampSegments);
        for(var span:spans) {
            if(span==null)continue;
            // 涵洞与短跨都按规划路面落块，防止实时高度复算重新跟随水底。
            if(span.type()==SpanType.BRIDGE || span.type()==SpanType.ROAD_CROSSING || span.type()==SpanType.CULVERT) {
                Integer first = indices.find(span.start()), second = indices.find(span.end());
                if(first!=null && second!=null)mark(flags,Math.max(0,Math.min(first,second)-ramps),
                        Math.min(flags.length-1,Math.max(first,second)+ramps),PRESERVE);
                else if (span.type() == SpanType.BRIDGE) unmatched++;
            }
            int bit=(span.type()==SpanType.ROAD_CROSSING || span.type()==SpanType.CULVERT)?DIRECT:span.type()==SpanType.NETWORK_REUSE?REUSE:
                    span.type()==SpanType.PROTECTED_GAP?GAP:span.type()==SpanType.TUNNEL?TUNNEL:
                    span.type()==SpanType.JUNCTION_ANCHOR || span.type()==SpanType.TUNNEL_JUNCTION?JUNCTION:0;
            if(bit==0)continue;
            Integer first = bit == JUNCTION ? indices.find(span.start()) : resolveStationIndex(indices, centers, span.start());
            Integer second = bit == JUNCTION ? indices.find(span.end()) : resolveStationIndex(indices, centers, span.end());
            // 此处只接收本道路自有跨度，外部洞口另由切片保存。失配锚点不能证明接驳连续。
            if(first==null || second==null){unmatched++;continue;}
            mark(flags,Math.max(0,Math.min(first,second)),Math.min(flags.length-1,Math.max(first,second)),bit);
        }
        return new Masks(flags,unmatched);
    }
    private static void mark(byte[] flags,int start,int end,int bit) {
        for(int i=start;i<=end;i++)flags[i]|=(byte)bit;
    }
    /** 优先精确三维站，其次同列，近站仍并列取最早站，避免改变原有容差。 */
    private static Integer resolveStationIndex(RoadSpanStationIndex indices,List<BlockPos> centers,BlockPos target) {
        if(target==null || centers.isEmpty())return null;
        Integer exact = indices.find(target);
        if (exact != null) return exact;
        int best=-1,bestDist=Integer.MAX_VALUE;
        for(int i=0;i<centers.size();i++) {
            BlockPos c=centers.get(i);if(c==null)continue;
            int d=Math.max(Math.abs(c.getX()-target.getX()),Math.abs(c.getZ()-target.getZ()));
            if(d<bestDist){bestDist=d;best=i;}
        }
        return best>=0 && bestDist<=SPAN_MASK_FALLBACK_TOLERANCE?best:null;
    }
    /** 私有位数组不外泄；生产按站只读，显式导出返回副本用于诊断和独立对拍。 */
    public static final class Masks {
        private final byte[] flags;
        private final int unmatched,tunnels,reuses,gaps;
        private Masks(byte[] flags,int unmatched) {
            this.flags=flags;this.unmatched=unmatched;
            int t=0,r=0,g=0;for(byte f:flags){if((f&TUNNEL)!=0)t++;if((f&REUSE)!=0)r++;if((f&GAP)!=0)g++;}
            tunnels=t;reuses=r;gaps=g;
        }
        public int size(){return flags.length;}
        /** 跨度有一端未定位时，不用这份掩码证明主路的接点可用。 */
        public int unmatchedCount() {
            return unmatched;
        }
        public boolean preserveGradeAt(int i){return (flags[i]&PRESERVE)!=0;}
        /** 局部改高须保留既有物理跨度、借道和路口锚点；缺口的预留高程也不能被改写。 */
        public boolean fixedGradeAt(int i) {
            return (flags[i] & (PRESERVE | REUSE | GAP | TUNNEL | JUNCTION)) != 0;
        }
        public boolean directCrossingAt(int i){return (flags[i]&DIRECT)!=0;}
        public boolean networkReuseAt(int i){return (flags[i]&REUSE)!=0;}
        public boolean protectedGapAt(int i){return (flags[i]&GAP)!=0;}
        public boolean tunnelAt(int i){return (flags[i]&TUNNEL)!=0;}
        public boolean junctionAt(int i){return (flags[i]&JUNCTION)!=0;}
        public int tunnelCount(){return tunnels;}
        public int networkReuseCount(){return reuses;}
        public int protectedGapCount(){return gaps;}
        public boolean[] preserveGrade(){return copy(PRESERVE);}
        public boolean[] directCrossing(){return copy(DIRECT);}
        public boolean[] networkReuse(){return copy(REUSE);}
        public boolean[] protectedGap(){return copy(GAP);}
        public boolean[] tunnel(){return copy(TUNNEL);}
        private boolean[] copy(int bit){boolean[] result=new boolean[flags.length];for(int i=0;i<flags.length;i++)result[i]=(flags[i]&bit)!=0;return result;}
    }
    /** 弱键回收后下次访问自动排空；显式清表用于诊断重建而非正确性前提。 */
    public static void clear(){CACHE.clear();}
    public static int size(){return CACHE.size();}
}
