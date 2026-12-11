package com.yuwatang.reservation;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import static com.yuwatang.reservation.Data.*;

/** Imports branch-owned items without replacing entire catalogs or brand drafts. */
@Service
class StoreServiceImports {
    static final List<String> HEADERS=FilesApi.HEADERS.get("services");
    static final List<String> OPTIONAL_HEADERS;
    static final List<String> TEMPLATE_HEADERS;
    static {
        var optional=new ArrayList<>(ServiceContentFields.IMPORT_COLUMNS);optional.add(0,"storeId");OPTIONAL_HEADERS=List.copyOf(optional);
        var headers=new ArrayList<>(HEADERS);headers.addAll(OPTIONAL_HEADERS);TEMPLATE_HEADERS=List.copyOf(headers);
    }
    final Data d;final CatalogService catalog;
    StoreServiceImports(Data d,CatalogService catalog){this.d=d;this.catalog=catalog;}
    record Target(String store,Map<String,Object> row){}
    record Change(String store,String id,boolean custom,int revision,boolean exists,Map<String,Object> profile,String action){}

    List<Target> targets(Admin a,List<Map<String,Object>> rows,String mode,List<String> requested){
        if(!Set.of("SELECTED","FILE").contains(mode))throw error(400,"请选择有效的门店指定方式。");
        var stores=new TreeSet<String>();
        if(mode.equals("SELECTED")){
            if(requested==null||requested.isEmpty()||requested.size()>100)throw error(400,"请先选择1至100家目标门店。");
            for(String store:requested){if(store==null||!store.matches("[A-Za-z0-9_-]{1,64}")||!stores.add(store))throw error(400,"目标门店编号无效或重复。");a.store(store);catalog.store(store);}
        }else if(requested!=null&&!requested.isEmpty())throw error(400,"按表格指定门店时，请清空页面所选门店。");
        if(rows.isEmpty())throw error(400,"请至少填写一行门店品项资料。");
        List<Target> result=new ArrayList<>();
        for(var row:rows){
            String sid=str(row,"storeId");
            if(mode.equals("FILE")){
                if(!sid.matches("[A-Za-z0-9_-]{1,64}"))throw error(400,"第"+row.get("_row")+"行缺少有效 storeId。");
                a.store(sid);catalog.store(sid);result.add(new Target(sid,row));
            }else{
                if(!sid.isEmpty())throw error(400,"第"+row.get("_row")+"行已填写 storeId，请选择“按表格指定门店”，或清空该列后重试。");
                for(String store:stores)result.add(new Target(store,row));
            }
            if(result.size()>5000)throw error(400,"展开到各门店后单次最多5000个品项，请拆分导入。");
        }
        return result;
    }

    @Transactional public Map<String,Object> importItems(Admin a,List<Map<String,Object>> rows,String mode,List<String> requested,boolean commit,String expected){
        var targets=targets(a,rows,mode,requested);
        var storeIds=new TreeSet<String>();targets.forEach(target->storeIds.add(target.store()));
        if(commit){
            catalog.guard(storeIds.stream().map(store->"store:"+store).toList());
            for(String store:storeIds)d.one("SELECT id FROM store WHERE id=? FOR UPDATE",store);
        }
        var profiles=new TreeMap<String,Object>();var current=new HashMap<String,List<Map<String,Object>>>();
        for(String store:storeIds){profiles.put(store,catalog.store(store).get("profileJson"));current.put(store,catalog.storeServices(store,false).stream().sorted(Comparator.comparing(item->str(item,"id"))).toList());}
        List<String> errors=new ArrayList<>();List<Change> changes=new ArrayList<>();List<Map<String,Object>> preview=new ArrayList<>();
        var unique=new HashSet<String>();var names=new HashMap<String,String>();var brand=catalog.brandServices();
        for(var target:targets)try{
            var row=target.row();String store=target.store(),sid=text(row,"id",1,64);
            if(!sid.matches("[A-Za-z0-9_-]+"))throw error(400,"品项编号仅支持字母、数字、横线和下划线。");
            if(!unique.add(store+"\n"+sid))throw error(400,"同一门店品项 ID 在文件中重复。");
            var existing=current.get(store).stream().filter(item->sid.equals(str(item,"id"))).findFirst();
            if(current.get(store).stream().filter(item->sid.equals(str(item,"id"))).count()>1)throw error(400,"本店此编号对应多条项目，请先核对后导入。");
            Map<String,Object> before=existing.orElse(null);
            var contentChanges=ServiceContentFields.importFields(row);
            boolean contentOnly=ServiceContentFields.contentOnly(row,contentChanges);
            if(contentOnly&&before==null)throw error(400,"只更新步骤或详情图时，必须使用本店已有品项 ID。");
            String name=contentOnly?str(before,"name"):text(row,"name",1,60);
            String nameKey=store+"\n"+name.toLowerCase(Locale.ROOT),otherId=names.putIfAbsent(nameKey,sid);
            if(otherId!=null&&!otherId.equals(sid))throw error(400,"同一门店同名品项使用了不同 ID，请核对。");
            if(before==null&&current.get(store).stream().anyMatch(item->name.equalsIgnoreCase(str(item,"name"))))throw error(400,"本店已存在同名品项，请沿用已有品项 ID，避免重复新增。");
            var saved=d.rows("SELECT * FROM store_service WHERE store_id=? AND service_id=?",store,sid);
            var base=before!=null?before:brand.stream().filter(item->sid.equals(str(item,"id"))).findFirst().orElse(Map.of());
            var profile=new LinkedHashMap<String,Object>(saved.isEmpty()?base:d.object(saved.get(0).get("profileJson")));
            for(String key:List.of("id","storeId","source","brandEnabled","overridden","version"))profile.remove(key);
            boolean custom=before==null||"STORE".equals(str(before,"source"));
            if(!contentOnly){
                profile.put("name",name);
                for(String field:List.of("subtitle","category","duration","image","description"))profile.put(field,text(row,field,0,field.equals("description")?3000:field.equals("image")?300:100));
                profile.put("enabled",FilesApi.flag(row,"enabled",true));AdminService.safeImages(profile);
                if(!custom&&bool(profile,"enabled")&&!bool(before,"brandEnabled"))throw error(400,"总部品牌模板已停用，引用的门店品项不能单独上架。");
            }
            profile.putAll(contentChanges);
            if(before==null){profile.putIfAbsent("english","");profile.putIfAbsent("tag","");profile.putIfAbsent("steps",List.of());profile.putIfAbsent("sortOrder",0);}
            boolean same=before!=null
                && (contentOnly||HEADERS.stream().filter(field->!field.equals("id")).allMatch(field->Objects.equals(before.getOrDefault(field,""),profile.get(field))))
                && contentChanges.entrySet().stream().allMatch(entry->Objects.equals(before.get(entry.getKey()),entry.getValue()));
            String action=before==null?"新增":same?"跳过":"更新";
            changes.add(new Change(store,sid,custom,before==null?1:integer(before,"version",0)+1,!saved.isEmpty(),profile,action));
            var view=new LinkedHashMap<String,Object>();view.put("storeId",store);view.put("storeName",str(d.object(profiles.get(store)),"name"));view.put("id",sid);view.put("name",name);view.put("action",action);view.put("enabled",contentOnly?before.get("enabled"):profile.get("enabled"));
            for(String key:ServiceContentFields.IMPORT_COLUMNS)if(row.containsKey(key)){
                view.put(key,contentChanges.containsKey(key)?contentChanges.get(key):"留空，不覆盖");
            }
            preview.add(view);
        }catch(org.springframework.web.server.ResponseStatusException e){
            if(errors.size()<100)errors.add("第"+target.row().get("_row")+"行 / "+target.store()+"："+e.getReason());
        }
        var snapshot=new LinkedHashMap<String,Object>();snapshot.put("actor",a.id());snapshot.put("targets",targets);snapshot.put("stores",profiles);snapshot.put("current",current);snapshot.put("changes",changes);
        String token=digest(snapshot);
        if(commit){
            if(!errors.isEmpty())throw error(400,"文件未通过预检，整批未保存："+errors.get(0));
            if(expected==null||expected.isEmpty())throw error(400,"请先预检门店品项文件，再确认导入。");
            if(!token.equals(expected))throw error(409,"文件、目标门店或品项在预检后发生变化，整批未保存，请重新预检。");
            for(var change:changes)if(!change.action().equals("跳过")){
                if(change.exists())d.update("UPDATE store_service SET profile_json=?,revision=?,updated_at=? WHERE store_id=? AND service_id=?",d.stringify(change.profile()),change.revision(),now(),change.store(),change.id());
                else d.update("INSERT INTO store_service VALUES(?,?,?,?,?,?)",change.store(),change.id(),change.custom(),d.stringify(change.profile()),change.revision(),now());
            }
            catalog.invalidateSite();
            for(String store:storeIds)d.audit(a,store,"import.store-services",store,"门店品项增量导入：处理="+changes.stream().filter(change->store.equals(change.store())).count());
        }
        var result=new LinkedHashMap<String,Object>();result.put("valid",errors.isEmpty());result.put("total",rows.size());result.put("operations",targets.size());result.put("storeCount",storeIds.size());result.put("errors",errors);result.put("rows",preview.stream().limit(50).toList());result.put("imported",commit?changes.size():0);result.put("created",changes.stream().filter(change->change.action().equals("新增")).count());result.put("updated",changes.stream().filter(change->change.action().equals("更新")).count());result.put("skipped",changes.stream().filter(change->change.action().equals("跳过")).count());result.put("previewToken",errors.isEmpty()?token:"");result.put("servicesSavedAsDraft",false);return result;
    }

    String digest(Object value){
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(d.stringify(canonical(value)).getBytes(StandardCharsets.UTF_8)));}
        catch(java.security.NoSuchAlgorithmException e){throw new IllegalStateException(e);}
    }
    Object canonical(Object value){
        if(value instanceof Target target)return canonical(Map.of("store",target.store(),"row",target.row()));
        if(value instanceof Change change)return canonical(Map.of("store",change.store(),"id",change.id(),"custom",change.custom(),"revision",change.revision(),"exists",change.exists(),"profile",change.profile(),"action",change.action()));
        if(value instanceof Map<?,?> map){var result=new TreeMap<String,Object>();map.forEach((key,item)->result.put(key.toString(),canonical(item)));return result;}
        if(value instanceof Collection<?> list)return list.stream().map(this::canonical).toList();
        return value;
    }
}

@RestController
class StoreServiceImportsApi {
    final AuthService auth;final FilesApi files;final StoreServiceImports imports;final ImportGuides guides;
    StoreServiceImportsApi(AuthService auth,FilesApi files,StoreServiceImports imports,ImportGuides guides){this.auth=auth;this.files=files;this.imports=imports;this.guides=guides;}
    @GetMapping("/api/admin/imports/store-services/template") @Permit("services:write")
    ResponseEntity<byte[]> template()throws IOException{return files.workbook("裕和堂-门店品项资料-模板.xlsx",StoreServiceImports.TEMPLATE_HEADERS,List.of());}
    @GetMapping("/api/admin/import-guides/store-services") @Permit("services:write")
    ImportGuides.Guide guide(){return ImportGuides.describe("store-services");}
    @GetMapping("/api/admin/import-guides/store-services/example") @Permit("services:write")
    ResponseEntity<byte[]> example()throws IOException{return guides.exampleFile("store-services");}
    @PostMapping("/api/admin/imports/store-services") @Permit("services:write")
    Map<String,Object> upload(HttpServletRequest request,@RequestPart MultipartFile file,@RequestParam(defaultValue="SELECTED")String mode,
            @RequestParam(required=false)List<String> storeIds,@RequestParam(defaultValue="false")boolean commit,@RequestParam(defaultValue="")String previewToken)throws IOException{
        return imports.importItems(auth.admin(request),files.parse(file,StoreServiceImports.HEADERS,StoreServiceImports.OPTIONAL_HEADERS),mode,storeIds,commit,previewToken);
    }
}
