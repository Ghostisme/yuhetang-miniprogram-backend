package com.yuwatang.reservation;

import java.util.LinkedHashMap;
import java.util.Map;
import static com.yuwatang.reservation.Data.error;

/** Independent About cover. A missing legacy field inherits once; an empty image hides the cover. */
final class AboutContent {
    private AboutContent() {}

    static Map<String,Object> read(Map<String,Object> site) {
        Object value=site.get("about");
        if(value instanceof Map<?,?> map) return image(map.get("image"));
        Object hero=site.get("hero");
        return image(hero instanceof Map<?,?> map?map.get("image"):"");
    }

    static Map<String,Object> saved(Map<String,Object> input,Map<String,Object> previous) {
        // Old admin clients/import tools omit this field. Preserve the previous
        // About cover, not their new home cover, to avoid linking the two again.
        if(!input.containsKey("about")) return read(previous);
        if(!(input.get("about") instanceof Map<?,?> map)||!(map.get("image") instanceof String path))
            throw error(400,"请从素材库选择关于裕和堂封面，或移除图片。");
        if(path.length()>300) throw error(400,"关于裕和堂封面路径过长。");
        return image(path);
    }

    private static Map<String,Object> image(Object value) {
        var result=new LinkedHashMap<String,Object>();
        result.put("image",value instanceof String path?path.trim():"");
        return result;
    }
}
