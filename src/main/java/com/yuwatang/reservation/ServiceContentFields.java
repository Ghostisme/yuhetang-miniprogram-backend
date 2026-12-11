package com.yuwatang.reservation;

import java.util.*;
import java.util.regex.Pattern;
import static com.yuwatang.reservation.Data.*;

/** Optional, ordered fields shared by the service editors and both importers. */
final class ServiceContentFields {
    static final List<String> IMPORT_COLUMNS=List.of("steps","detailImages");
    static final int MAX_STEPS=20, MAX_IMAGES=12;
    static final String CLEAR="【清空】";
    private static final Pattern DETAIL_IMAGE=Pattern.compile(
        "/(?:media|uploads)/(?:[A-Za-z0-9_-]+/)*[A-Za-z0-9_-]+\\.(?i:jpe?g|png|webp)");
    private ServiceContentFields(){}

    static Map<String,Object> importFields(Map<String,Object> row){
        Map<String,Object> changes=new LinkedHashMap<>();
        for(String key:IMPORT_COLUMNS){
            String cell=str(row,key).strip();
            if(!cell.isEmpty())changes.put(key,CLEAR.equals(cell)?List.of():list(key,Arrays.asList(cell.split("\\R"))));
        }
        return changes;
    }

    static boolean contentOnly(Map<String,Object> row,Map<String,Object> changes){
        if(!str(row,"name").isBlank()||changes.isEmpty())return false;
        if(List.of("subtitle","category","duration","image","description","enabled").stream().anyMatch(key->!str(row,key).isBlank()))
            throw error(400,"只更新养护步骤或详情图时，除 ID、门店和新列外请留空；如需更新整条品项请填写名称。");
        return true;
    }

    static void normalize(Map<String,Object> item){
        for(String key:IMPORT_COLUMNS)if(item.containsKey(key))item.put(key,list(key,item.get(key)));
    }

    static List<String> list(String key,Object value){
        boolean steps=key.equals("steps");
        String label=steps?"养护步骤":"详情图";
        if(!(value instanceof List<?> entries))throw error(400,label+"须为有序列表。");
        List<String> result=new ArrayList<>();
        Set<String> images=new HashSet<>();
        for(Object entry:entries){
            if(!(entry instanceof String raw))throw error(400,label+"须填写文本。");
            String line=raw.strip();
            if(line.isEmpty())continue;
            if(steps){
                if(line.length()>300)throw error(400,"每条养护步骤不超过300字。");
            }else{
                if(line.length()>300||!DETAIL_IMAGE.matcher(line).matches())
                    throw error(400,"详情图须填写 /uploads/ 或 /media/ 下的 JPG、PNG、WebP 素材路径。");
                if(!images.add(line))continue;
            }
            result.add(line);
            if(result.size()>(steps?MAX_STEPS:MAX_IMAGES))
                throw error(400,steps?"养护步骤最多20条。":"详情图最多12张。");
        }
        return result;
    }
}
