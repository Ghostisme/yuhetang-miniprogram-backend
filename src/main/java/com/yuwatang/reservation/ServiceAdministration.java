package com.yuwatang.reservation;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import java.util.*;
import static com.yuwatang.reservation.Data.*;

/** Headquarters manages branch records without transferring their ownership. */
@Service
class ServiceAdministration {
    final Data d; final CatalogService catalog;
    ServiceAdministration(Data d,CatalogService catalog){this.d=d;this.catalog=catalog;}

    void headquarters(Admin a){if(!a.hq())throw error(403,"全部门店品项管理需要总部范围授权。");}

    Map<String,Object> list(Admin a,Map<String,String> filters){
        headquarters(a);
        String store=filters.getOrDefault("storeId","").trim(),search=filters.getOrDefault("search","").trim().toLowerCase(Locale.ROOT),enabled=filters.getOrDefault("enabled","");
        if(search.length()>80)throw error(400,"搜索条件最多80字。");
        if(!Set.of("","true","false").contains(enabled))throw error(400,"请选择有效的上下架状态。");
        int page=integer(filters,"page",1),size=integer(filters,"pageSize",20);
        if(page<1||size<1||size>100)throw error(400,"分页参数不正确。");
        if(!store.isEmpty())catalog.store(store);
        var stores=d.rows("SELECT * FROM store"+(store.isEmpty()?"":" WHERE id=?")+" ORDER BY name,id",store.isEmpty()?new Object[]{}:new Object[]{store});
        var overrides=d.rows("SELECT * FROM store_service");var brand=catalog.brandServices();
        List<Map<String,Object>> rows=new ArrayList<>();
        for(var branch:stores){
            String sid=str(branch,"id");
            for(var item:catalog.mergeServices(branch,brand,overrides.stream().filter(row->sid.equals(str(row,"storeId"))).toList(),false)){
                if(!search.isEmpty()&&!List.of("name","id","category").stream().anyMatch(key->str(item,key).toLowerCase(Locale.ROOT).contains(search)))continue;
                var row=new LinkedHashMap<>(item);row.put("storeName",branch.get("name"));row.put("storeEnabled",bool(branch,"enabled"));rows.add(row);
            }
        }
        int on=(int)rows.stream().filter(row->bool(row,"enabled")).count();
        var filtered=rows.stream().filter(row->enabled.isEmpty()||bool(row,"enabled")==Boolean.parseBoolean(enabled)).toList();
        int actual=Math.min(page,Math.max(1,(filtered.size()+size-1)/size)),start=Math.min(filtered.size(),(actual-1)*size);
        return Map.of("items",filtered.subList(start,Math.min(filtered.size(),start+size)),"total",filtered.size(),"page",actual,"pageSize",size,"enabledTotal",on,"disabledTotal",rows.size()-on);
    }

    boolean enabled(Map<String,Object> input){if(!(input.get("enabled") instanceof Boolean value))throw error(400,"请明确选择上架或下架。");return value;}

    @Transactional public Map<String,Object> status(Admin a,String store,String service,Map<String,Object> input){
        a.store(store);boolean value=enabled(input);catalog.guard("store:"+store);d.one("SELECT id FROM store WHERE id=? FOR UPDATE",store);
        return update(a,store,service,value,integer(input,"version",-1));
    }

    @Transactional public Map<String,Object> bulk(Admin a,Map<String,Object> input){
        headquarters(a);boolean value=enabled(input);
        if(!(input.get("items") instanceof List<?> items)||items.isEmpty()||items.size()>200)throw error(400,"请选中1至200个门店品项。");
        List<Map<String,Object>> targets=new ArrayList<>();Set<String> unique=new HashSet<>();SortedSet<String> stores=new TreeSet<>();
        for(Object item:items){
            if(!(item instanceof Map<?,?>))throw error(400,"品项格式不正确。");
            var row=d.object(item);String store=text(row,"storeId",1,80),service=text(row,"id",1,100);
            if(!unique.add(store+"\n"+service))throw error(400,"同一门店品项不能重复提交。");
            if(integer(row,"version",-1)<0)throw error(400,"缺少品项版本，请刷新后重试。");
            a.store(store);stores.add(store);targets.add(row);
        }
        catalog.guard(stores.stream().map(store->"store:"+store).toList());
        for(String store:stores)d.one("SELECT id FROM store WHERE id=? FOR UPDATE",store);
        List<Map<String,Object>> changed=new ArrayList<>();
        for(var target:targets)changed.add(update(a,str(target,"storeId"),str(target,"id"),value,integer(target,"version",-1)));
        return Map.of("items",changed,"total",changed.size());
    }

    Map<String,Object> update(Admin a,String store,String service,boolean enabled,int expected){
        var previous=catalog.storeServices(store,false).stream().filter(row->service.equals(str(row,"id"))).findFirst().orElseThrow(()->error(404,"门店品项不存在，请刷新后重试。"));
        if(expected!=integer(previous,"version",0))throw error(409,"品项已被其他人修改，本次操作未保存，请刷新后重试。");
        if(enabled&&!bool(previous,"brandEnabled"))throw error(409,"总部品牌模板已停用，请先发布启用后的品牌模板。");
        if(enabled==bool(previous,"enabled"))return previous;
        var existing=d.rows("SELECT * FROM store_service WHERE store_id=? AND service_id=?",store,service);
        var profile=existing.isEmpty()?new LinkedHashMap<>(previous):d.object(existing.get(0).get("profileJson"));
        if(existing.isEmpty())for(String key:List.of("id","storeId","source","brandEnabled","overridden","version"))profile.remove(key);
        // Only change the switch. Preserve all existing prices, descriptions and metadata.
        profile.put("enabled",enabled);int revision=expected+1;
        if(existing.isEmpty())d.update("INSERT INTO store_service VALUES(?,?,?,?,?,?)",store,service,false,d.stringify(profile),revision,now());
        else d.update("UPDATE store_service SET profile_json=?,revision=?,updated_at=? WHERE store_id=? AND service_id=?",d.stringify(profile),revision,now(),store,service);
        catalog.invalidateSite();d.audit(a,store,"service.status",service,(enabled?"上架":"下架")+"门店品项："+str(previous,"name"));
        return catalog.storeServices(store,false).stream().filter(row->service.equals(str(row,"id"))).findFirst().orElseThrow();
    }
}

@RestController
class ServiceAdministrationApi {
    final ServiceAdministration services;final AuthService auth;
    ServiceAdministrationApi(ServiceAdministration services,AuthService auth){this.services=services;this.auth=auth;}
    @GetMapping("/api/admin/services") @Permit("services:read")
    Map<String,Object> list(HttpServletRequest request,@RequestParam Map<String,String> filters){return services.list(auth.admin(request),filters);}
    @PutMapping("/api/admin/services/status") @Permit("services:write")
    Map<String,Object> bulk(HttpServletRequest request,@RequestBody Map<String,Object> input){return services.bulk(auth.admin(request),input);}
    @PutMapping("/api/admin/stores/{store}/services/{service}/status") @Permit("services:write")
    Map<String,Object> status(HttpServletRequest request,@PathVariable String store,@PathVariable String service,@RequestBody Map<String,Object> input){return services.status(auth.admin(request),store,service,input);}
}
