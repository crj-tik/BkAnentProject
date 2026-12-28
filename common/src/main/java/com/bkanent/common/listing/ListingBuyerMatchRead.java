package com.bkanent.common.listing;

import java.io.Serializable;
import java.math.BigDecimal;
import java.util.List;

/** 仅原买方匹配动作使用的有界真源读取/原版本复查；不包含任何业主私有资料。 */
public final class ListingBuyerMatchRead {
    private ListingBuyerMatchRead(){}
    public static final int MAX_PAGE=100;
    public static final int MAX_RECHECK=20;
    public record Query(String districtCode,String budgetUpperYuan,String cursor,Integer bedrooms,Integer livingRooms,
                        List<Expected> refs,String projectKey) implements Serializable {
        public Query(String districtCode,String budgetUpperYuan,String cursor,Integer bedrooms,Integer livingRooms,List<Expected> refs){
            this(districtCode,budgetUpperYuan,cursor,bedrooms,livingRooms,refs,null);
        }
        public Query {
            if(projectKey!=null&&!projectKey.matches("[0-9a-f]{64}")||districtCode==null||!districtCode.matches("[0-9]{6}")||budgetUpperYuan==null
                    ||!budgetUpperYuan.matches("(?:[1-9][0-9]{0,13}(?:\\.[0-9]{1,2})?|0\\.(?:0[1-9]|[1-9][0-9]?))")
                    ||new BigDecimal(budgetUpperYuan).signum()<=0||cursor!=null&&(cursor.length()>512||cursor.isBlank())
                    ||bedrooms!=null&&bedrooms<0||livingRooms!=null&&livingRooms<0)throw invalid();
            refs=refs==null?List.of():List.copyOf(refs);
            if(refs.size()>MAX_RECHECK||!refs.isEmpty()&&cursor!=null||refs.stream().map(Expected::listingRef).distinct().count()!=refs.size())throw invalid();
        }
        public boolean check(){return !refs.isEmpty();}
    }
    public record Expected(ListingRef listingRef,String revision,String contentHash) implements Serializable {
        public Expected {
            if(listingRef==null||!"legacy-local".equals(listingRef.sourceSystem())||!listingRef.sourceId().matches("[1-9][0-9]{0,18}")
                    ||revision==null||!revision.matches("listing-v[0-9]{1,19}")||contentHash==null||!contentHash.matches("[0-9a-f]{64}"))
                throw invalid();
            try{Long.parseLong(listingRef.sourceId());Long.parseLong(revision.substring(9));}catch(NumberFormatException ex){throw invalid();}
        }
    }
    /** 搜索只返回已核符合项；复查严格每原引用一个状态，不可访问时不回任何事实。 */
    public record Reply(String requestId,List<ListingSnapshotBatchReadItem> items,String nextCursor,
                        com.bkanent.common.rag.RagAuthEnvelope proof) implements Serializable {
        public Reply(String requestId,List<ListingSnapshotBatchReadItem> items,String nextCursor){this(requestId,items,nextCursor,null);}
        public Reply {
            if(requestId==null||!requestId.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")||items==null
                    ||items.size()>MAX_PAGE||nextCursor!=null&&(nextCursor.length()>512||nextCursor.isBlank()))throw invalid();
            items=List.copyOf(items);
        }
    }
    private static IllegalArgumentException invalid(){return new IllegalArgumentException("INVALID_BUYER_MATCH_SOURCE_REQUEST");}
}
