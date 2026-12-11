package com.yuwatang.reservation;

import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import org.springframework.test.web.servlet.MockMvc;
import static com.yuwatang.reservation.Data.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

@SpringBootTest(properties={
    "spring.datasource.url=jdbc:h2:mem:yht_store_imports;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=15000",
    "spring.datasource.username=sa","spring.datasource.password=","app.mode=local",
    "app.data-dir=target/isolated-store-imports","app.jwt-secret=store-imports-isolated-more-than-32-characters",
    "app.admin-password=Yht@9800dev","app.pms.enabled=false",
    "app.wechat.app-id=","app.wechat.secret=","app.wechat.service-app-id=","app.wechat.service-secret=",
    "app.sms.secret-id=","app.sms.secret-key="
})
@AutoConfigureMockMvc @TestInstance(TestInstance.Lifecycle.PER_CLASS)
class StoreServiceImportsIntegrationTest {
    @Autowired MockMvc mvc;@Autowired Data d;@Autowired AuthService auth;@Autowired CatalogService catalog;@Autowired FilesApi files;
    @Autowired ScheduledAnnotationBeanPostProcessor scheduler;
    String hq,branch;List<String> stores;
    @BeforeAll void isolate(){scheduler.destroy();}
    @BeforeEach void reset(){
        d.update("DELETE FROM store_service");
        stores=d.rows("SELECT * FROM store ORDER BY id").stream().map(row->{var profile=d.object(row.get("profileJson"));profile.put("catalogMode","INDEPENDENT");String id=str(row,"id");d.update("UPDATE store SET profile_json=? WHERE id=?",d.stringify(profile),id);return id;}).toList();
        catalog.invalidateSite();hq=token("hq");branch=token("yuyao-manager");
    }
    String token(String id){return auth.token(id,"ADMIN",integer(d.one("SELECT token_version FROM app_user WHERE id=?",id),"tokenVersion",0));}
    String role(String store,String permission){String role=id(),user=id();d.update("INSERT INTO app_role VALUES(?,?,?,?)",role,"导入测试岗位",store.isEmpty()?"GLOBAL":"STORE",false);d.update("INSERT INTO role_permission VALUES(?,?)",role,permission);d.update("INSERT INTO app_user VALUES(?,?,?,?,?,?,?,?)",user,user,"导入测试","unused",store.isEmpty()?null:store,true,0,now());d.update("INSERT INTO user_role VALUES(?,?)",user,role);return token(user);}
    Map<String,Object> row(String id,String name){return new LinkedHashMap<>(Map.of("id",id,"name",name,"subtitle","三年陈蕲艾制绒","category","商品介绍","duration","实物商品","image","/uploads/example.jpg","description","正式商品资料","enabled","true"));}
    byte[] workbook(List<Map<String,Object>> rows,boolean storeColumn)throws Exception{
        var headers=storeColumn?StoreServiceImports.TEMPLATE_HEADERS:StoreServiceImports.HEADERS;
        return files.workbook("items.xlsx",headers,rows.stream().map(row->headers.stream().map(key->row.getOrDefault(key,"")).toList()).toList()).getBody();
    }
    Map<String,Object> call(String token,byte[] file,String mode,List<String> targets,boolean commit,String preview,int status)throws Exception{
        var request=multipart("/api/admin/imports/store-services").file(new MockMultipartFile("file","items.xlsx","application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",file)).param("mode",mode).param("commit",Boolean.toString(commit)).param("previewToken",preview);
        if(token!=null)request.header("Authorization","Bearer "+token);
        if(targets!=null&&!targets.isEmpty())request.param("storeIds",targets.toArray(String[]::new));
        var response=mvc.perform(request).andReturn().getResponse();String text=response.getContentAsString(StandardCharsets.UTF_8);assertEquals(status,response.getStatus(),text);return d.object(text);
    }
    Map<String,Object> preview(String token,byte[] file,String mode,List<String> targets)throws Exception{return call(token,file,mode,targets,false,"",200);}
    Map<String,Object> commit(String token,byte[] file,String mode,List<String> targets)throws Exception{
        var plan=preview(token,file,mode,targets);assertEquals(true,plan.get("valid"),d.stringify(plan));return call(token,file,mode,targets,true,str(plan,"previewToken"),200);
    }
    Map<String,Object> raw(String store,String id){return d.one("SELECT * FROM store_service WHERE store_id=? AND service_id=?",store,id);}

    @Test void oldEightColumnFileImportsTwoProductsToAllNineStoresAndCanRepeat()throws Exception{
        assertEquals(9,stores.size());var bytes=workbook(List.of(row("product-moxa","三年陈蕲艾条"),row("product-patch","元气昼夜艾灸贴")),false);
        var original=d.one("SELECT * FROM site_config WHERE id='brand'");var plan=preview(hq,bytes,"SELECTED",stores);
        assertEquals(true,plan.get("valid"));assertEquals(18,integer(plan,"created",0));assertEquals(18,integer(plan,"operations",0));assertEquals(0,d.count("SELECT COUNT(*) FROM store_service"));
        var saved=call(hq,bytes,"SELECTED",stores,true,str(plan,"previewToken"),200);assertEquals(false,saved.get("servicesSavedAsDraft"));assertEquals(18,d.count("SELECT COUNT(*) FROM store_service"));
        for(String store:stores){assertEquals(2,catalog.storeServices(store,true).size());assertEquals("INDEPENDENT",str(d.object(catalog.store(store).get("profileJson")),"catalogMode"));}
        assertEquals(original,d.one("SELECT * FROM site_config WHERE id='brand'"));
        var repeated=commit(hq,bytes,"SELECTED",stores);assertEquals(0,integer(repeated,"created",-1));assertEquals(18,integer(repeated,"skipped",0));assertEquals(18,d.count("SELECT COUNT(*) FROM store_service"));
    }
    @Test void idUpsertPreservesPricesStepsExtraFieldsAndOtherRecords()throws Exception{
        var data=row("moxa-import","三年陈蕲艾条");byte[] bytes=workbook(List.of(data),false);commit(hq,bytes,"SELECTED",List.of("yuyao"));
        var profile=d.object(raw("yuyao","moxa-import").get("profileJson"));profile.put("priceFen",12800);profile.put("english","KEEP ENGLISH");profile.put("steps",List.of("保留步骤"));profile.put("extension",Map.of("keep",true));d.update("UPDATE store_service SET profile_json=? WHERE store_id='yuyao' AND service_id='moxa-import'",d.stringify(profile));
        d.update("INSERT INTO store_service VALUES(?,?,?,?,?,?)","yuyao","history",true,d.stringify(Map.of("name","历史下架资料","enabled",false,"priceFen",9900)),6,now());var history=raw("yuyao","history");
        data.put("description","更新后的商品说明");data.put("enabled","false");var changed=commit(hq,workbook(List.of(data),false),"SELECTED",List.of("yuyao"));assertEquals(1,integer(changed,"updated",0));
        var after=d.object(raw("yuyao","moxa-import").get("profileJson"));profile.put("description","更新后的商品说明");profile.put("enabled",false);assertEquals(profile,after);assertEquals(history,raw("yuyao","history"));assertEquals(2,integer(raw("yuyao","moxa-import"),"revision",0));
    }
    @Test void rowStoreIdsSupportDifferentDataAndSameIdAcrossStores()throws Exception{
        var first=row("same-id","门店甲商品");first.put("storeId","yuyao");var second=row("same-id","门店乙商品");second.put("storeId","bai-le-men");
        var saved=commit(hq,workbook(List.of(first,second),true),"FILE",List.of());assertEquals(2,integer(saved,"storeCount",0));assertEquals("门店甲商品",str(d.object(raw("yuyao","same-id").get("profileJson")),"name"));assertEquals("门店乙商品",str(d.object(raw("bai-le-men","same-id").get("profileJson")),"name"));
    }
    @Test void contentOnlyImportUpdatesStepsAndOrderedDetailImagesWithoutChangingOtherFields()throws Exception{
        var original=row("detail","肩颈养护");original.put("enabled","false");commit(hq,workbook(List.of(original),false),"SELECTED",List.of("yuyao","bai-le-men"));
        var before=d.object(raw("yuyao","detail").get("profileJson"));before.put("priceFen",16800);before.put("extension",Map.of("keep",true));
        d.update("UPDATE store_service SET profile_json=? WHERE store_id='yuyao' AND service_id='detail'",d.stringify(before));
        var other=raw("bai-le-men","detail");
        var row=new LinkedHashMap<String,Object>(Map.of("id","detail","storeId","yuyao","steps"," 沟通需求 \r\n\r\n体验养护\n沟通需求 ",
            "detailImages"," /uploads/second.png\n/media/first.webp\n/uploads/second.png "));
        byte[] updated=workbook(List.of(row),true);
        var plan=preview(hq,updated,"FILE",List.of());assertEquals(1,integer(plan,"updated",0));assertEquals(before,d.object(raw("yuyao","detail").get("profileJson")));
        var expectedSteps=List.of("沟通需求","体验养护","沟通需求");var expectedImages=List.of("/uploads/second.png","/media/first.webp");
        var view=catalog.collection(plan,"rows").get(0);assertEquals(expectedSteps,view.get("steps"));assertEquals(expectedImages,view.get("detailImages"));assertEquals(false,view.get("enabled"));
        call(hq,updated,"FILE",List.of(),true,str(plan,"previewToken"),200);
        before.put("steps",expectedSteps);before.put("detailImages",expectedImages);
        assertEquals(before,d.object(raw("yuyao","detail").get("profileJson")));assertEquals(other,raw("bai-le-men","detail"));
        assertEquals(1,integer(commit(hq,updated,"FILE",List.of()),"skipped",0));
        row.put("steps","【清空】");row.put("detailImages","");commit(hq,workbook(List.of(row),true),"FILE",List.of());
        before.put("steps",List.of());assertEquals(before,d.object(raw("yuyao","detail").get("profileJson")));
        row.put("steps","");row.put("detailImages","【清空】");commit(hq,workbook(List.of(row),true),"FILE",List.of());
        before.put("detailImages",List.of());assertEquals(before,d.object(raw("yuyao","detail").get("profileJson")));
    }
    @Test void invalidOptionalContentAndUnknownIdFailBeforeAnyWrites()throws Exception{
        var ok=row("good","有效品项");ok.put("steps","沟通需求\n体验");
        var bad=row("bad","无效品项");
        for(String url:List.of("/uploads/../test.jpg","https://example.com/img.png","/uploads/x.svg","/media/%2e%2e/x.jpg","/uploads/a.jpg?x=1")){
            bad.put("detailImages",url);
            var bytes=workbook(List.of(ok,bad),true);var plan=preview(hq,bytes,"SELECTED",List.of("yuyao"));
            assertEquals(false,plan.get("valid"));assertTrue(str(plan,"errors").contains("第3行"));call(hq,bytes,"SELECTED",List.of("yuyao"),true,"",400);
        }
        bad.put("detailImages","");bad.put("steps",String.join("\n",Collections.nCopies(21,"步骤")));
        assertEquals(false,preview(hq,workbook(List.of(bad),true),"SELECTED",List.of("yuyao")).get("valid"));
        bad.put("steps","字".repeat(301));assertEquals(false,preview(hq,workbook(List.of(bad),true),"SELECTED",List.of("yuyao")).get("valid"));
        bad.put("steps","");bad.put("detailImages",String.join("\n",java.util.stream.IntStream.range(0,13).mapToObj(n->"/uploads/"+n+".jpg").toList()));
        assertEquals(false,preview(hq,workbook(List.of(bad),true),"SELECTED",List.of("yuyao")).get("valid"));
        var missing=new LinkedHashMap<String,Object>(Map.of("id","missing","steps","步骤"));
        assertEquals(false,preview(hq,workbook(List.of(missing),true),"SELECTED",List.of("yuyao")).get("valid"));
        assertEquals(0,d.count("SELECT COUNT(*) FROM store_service"));
    }
    @Test void branchPermissionAllowsOnlyOwnCatalogAndKeepsHeadquartersImportsProtected()throws Exception{
        byte[] bytes=workbook(List.of(row("branch-item","本店商品")),false);
        assertEquals(true,preview(branch,bytes,"SELECTED",List.of("yuyao")).get("valid"));commit(branch,bytes,"SELECTED",List.of("yuyao"));
        call(branch,bytes,"SELECTED",List.of("bai-le-men"),false,"",404);
        var other=row("other","跨店资料");other.put("storeId","bai-le-men");call(branch,workbook(List.of(other),true),"FILE",List.of(),false,"",404);
        call(role("yuyao","services:read"),bytes,"SELECTED",List.of("yuyao"),false,"",403);
        call(role("","imports:write"),bytes,"SELECTED",List.of("yuyao"),false,"",403);
        call(null,bytes,"SELECTED",List.of("yuyao"),false,"",401);
        var legacy=mvc.perform(multipart("/api/admin/imports/services").file(new MockMultipartFile("file","items.xlsx","application/octet-stream",bytes)).header("Authorization","Bearer "+branch)).andReturn().getResponse();assertEquals(403,legacy.getStatus());
    }
    @Test void invalidRowAndDuplicateIdRejectWholeBatchWithoutWrites()throws Exception{
        var good=row("good","有效商品");var bad=row("bad","无效商品");bad.put("image","/uploads/../private.jpg");var bytes=workbook(List.of(good,bad),false);
        var plan=preview(hq,bytes,"SELECTED",stores);assertEquals(false,plan.get("valid"));call(hq,bytes,"SELECTED",stores,true,"unused",400);assertEquals(0,d.count("SELECT COUNT(*) FROM store_service"));
        var duplicate=preview(hq,workbook(List.of(good,good),false),"SELECTED",List.of("yuyao"));assertEquals(false,duplicate.get("valid"));
        var typo=row("typo","状态错误");typo.put("enabled","TRUEE");assertEquals(false,preview(hq,workbook(List.of(typo),false),"SELECTED",List.of("yuyao")).get("valid"));
    }
    @Test void changedRecordFileOrTargetAfterPreviewRejectsAtomicCommit()throws Exception{
        var first=row("existing","三年陈蕲艾条");var file=workbook(List.of(first),false);commit(hq,file,"SELECTED",List.of("yuyao"));
        first.put("description","准备更新");file=workbook(List.of(first,row("new-one","另一商品")),false);var plan=preview(hq,file,"SELECTED",List.of("yuyao"));
        var old=d.object(raw("yuyao","existing").get("profileJson"));old.put("priceFen",6000);d.update("UPDATE store_service SET profile_json=?,revision=revision+1 WHERE store_id='yuyao' AND service_id='existing'",d.stringify(old));
        call(hq,file,"SELECTED",List.of("yuyao"),true,str(plan,"previewToken"),409);assertEquals(1,d.count("SELECT COUNT(*) FROM store_service"));assertEquals(old,d.object(raw("yuyao","existing").get("profileJson")));
        plan=preview(hq,file,"SELECTED",List.of("yuyao"));call(hq,file,"SELECTED",List.of("yuyao","bai-le-men"),true,str(plan,"previewToken"),409);assertEquals(1,d.count("SELECT COUNT(*) FROM store_service"));
        var changedFile=workbook(List.of(row("changed","文件被替换")),false);call(hq,changedFile,"SELECTED",List.of("yuyao"),true,str(plan,"previewToken"),409);call(hq,file,"SELECTED",List.of("yuyao"),true,"",400);
    }
    @Test void sameNameWithDifferentIdDoesNotCreateDuplicateOrOverwriteExisting()throws Exception{
        commit(hq,workbook(List.of(row("original","三年陈蕲艾条")),false),"SELECTED",List.of("yuyao"));
        var plan=preview(hq,workbook(List.of(row("another","三年陈蕲艾条")),false),"SELECTED",List.of("yuyao"));assertEquals(false,plan.get("valid"));assertEquals(1,d.count("SELECT COUNT(*) FROM store_service"));
    }
    @Test void inheritedBrandUsesOverrideAndRespectsHeadquartersDisable()throws Exception{
        var p=d.object(catalog.store("yuyao").get("profileJson"));p.put("catalogMode","INHERIT");d.update("UPDATE store SET profile_json=? WHERE id='yuyao'",d.stringify(p));
        var template=catalog.brandServices().stream().filter(x->bool(x,"enabled")).findFirst().orElseThrow();String sid=str(template,"id");var r=row(sid,"分店展示名称");
        commit(hq,workbook(List.of(r),false),"SELECTED",List.of("yuyao"));assertFalse(bool(raw("yuyao",sid),"custom"));assertEquals(1,catalog.storeServices("yuyao",false).stream().filter(x->sid.equals(str(x,"id"))).count());
        var config=d.one("SELECT * FROM site_config WHERE id='brand'");var published=d.object(config.get("publishedJson"));catalog.collection(published,"services").stream().filter(x->sid.equals(str(x,"id"))).forEach(x->x.put("enabled",false));
        try{d.update("UPDATE site_config SET published_json=? WHERE id='brand'",d.stringify(published));assertEquals(false,preview(hq,workbook(List.of(r),false),"SELECTED",List.of("yuyao")).get("valid"));}
        finally{d.update("UPDATE site_config SET published_json=? WHERE id='brand'",config.get("publishedJson"));catalog.invalidateSite();}
    }
    @Test void templatesGuidesAndExamplesAreAvailableToAuthorizedBranchOnly()throws Exception{
        for(String path:List.of("/api/admin/imports/store-services/template","/api/admin/import-guides/store-services","/api/admin/import-guides/store-services/example")){
            assertEquals(200,mvc.perform(get(path).header("Authorization","Bearer "+branch)).andReturn().getResponse().getStatus());
            assertEquals(403,mvc.perform(get(path).header("Authorization","Bearer "+role("yuyao","services:read"))).andReturn().getResponse().getStatus());
        }
        assertEquals(StoreServiceImports.TEMPLATE_HEADERS,ImportGuides.describe("store-services").fields().stream().map(ImportGuides.Field::key).toList());
        var bytes=mvc.perform(get("/api/admin/imports/store-services/template").header("Authorization","Bearer "+hq)).andReturn().getResponse().getContentAsByteArray();
        call(hq,bytes,"SELECTED",List.of("yuyao"),false,"",400);
    }
    @Test void scopeModeMustBeExplicitAndRejectsUnexpectedColumnsAndFormulas()throws Exception{
        var first=row("test","测试商品");first.put("storeId","yuyao");var bytes=workbook(List.of(first),true);
        call(hq,bytes,"SELECTED",List.of("yuyao"),false,"",400);call(hq,bytes,"FILE",List.of("yuyao"),false,"",400);call(hq,bytes,"invalid",List.of(),false,"",400);
        bytes=workbook(List.of(row("test","测试商品")),false);call(hq,bytes,"SELECTED",List.of(),false,"",400);call(hq,bytes,"FILE",List.of(),false,"",400);
        try(var book=new org.apache.poi.xssf.usermodel.XSSFWorkbook(new java.io.ByteArrayInputStream(bytes));var out=new java.io.ByteArrayOutputStream()){
            book.getSheetAt(0).getRow(1).getCell(1).setCellFormula("1+1");book.write(out);call(hq,out.toByteArray(),"SELECTED",List.of("yuyao"),false,"",400);
        }
        try(var book=new org.apache.poi.xssf.usermodel.XSSFWorkbook(new java.io.ByteArrayInputStream(bytes));var out=new java.io.ByteArrayOutputStream()){
            book.getSheetAt(0).getRow(0).createCell(8).setCellValue("unexpected");book.write(out);call(hq,out.toByteArray(),"SELECTED",List.of("yuyao"),false,"",400);
        }
    }
}
