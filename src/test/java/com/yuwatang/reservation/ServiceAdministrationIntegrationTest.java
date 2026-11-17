package com.yuwatang.reservation;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static com.yuwatang.reservation.Data.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

@SpringBootTest(properties={
    "spring.datasource.url=jdbc:h2:mem:yht_service_admin;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=15000",
    "spring.datasource.username=sa","spring.datasource.password=","app.mode=local",
    "app.data-dir=target/isolated-service-admin","app.jwt-secret=service-administration-isolated-tests-more-than-32-characters",
    "app.admin-password=Yht@9800dev","app.pms.enabled=false",
    "app.wechat.app-id=","app.wechat.secret=","app.wechat.service-app-id=","app.wechat.service-secret=",
    "app.wechat.customer-template=","app.wechat.service-template="
})
@AutoConfigureMockMvc
class ServiceAdministrationIntegrationTest {
    @Autowired MockMvc mvc;@Autowired Data d;@Autowired AuthService auth;@Autowired CatalogService catalog;
    String hq,branch,reader,branchReader;
    @BeforeEach void reset(){
        d.update("DELETE FROM store_service");
        for(String store:List.of("yuyao","bai-le-men")){
            var profile=d.object(catalog.store(store).get("profileJson"));profile.put("catalogMode","INDEPENDENT");
            d.update("UPDATE store SET profile_json=? WHERE id=?",d.stringify(profile),store);
        }
        add("yuyao","first",true);add("yuyao","second",false);add("bai-le-men","third",true);catalog.invalidateSite();
        hq=token("hq");branch=token("yuyao-manager");reader=readonly("");branchReader=readonly("yuyao");
    }
    String token(String id){return auth.token(id,"ADMIN",integer(d.one("SELECT token_version FROM app_user WHERE id=?",id),"tokenVersion",0));}
    String readonly(String store){
        String role=id(),user=id();d.update("INSERT INTO app_role VALUES(?,?,?,?)",role,"品项只读",store.isEmpty()?"GLOBAL":"STORE",false);
        d.update("INSERT INTO role_permission VALUES(?,?)",role,"services:read");
        d.update("INSERT INTO app_user VALUES(?,?,?,?,?,?,?,?)",user,user,"品项验收岗位","unused",store.isEmpty()?null:store,true,0,now());d.update("INSERT INTO user_role VALUES(?,?)",user,role);return token(user);
    }
    void add(String store,String id,boolean enabled){
        var profile=new LinkedHashMap<String,Object>(Map.of("name","HQ验收"+id,"category","独立项目","enabled",enabled,"priceFen",32800,"description","原始资料","steps",List.of("第一步"),"customMetadata",Map.of("keep",true)));
        d.update("INSERT INTO store_service VALUES(?,?,?,?,?,?)",store,id,true,d.stringify(profile),1,now());
    }
    Map<String,Object> call(MockHttpServletRequestBuilder request,String token,Object body,int expected)throws Exception{
        if(token!=null)request.header("Authorization","Bearer "+token);
        if(body!=null)request.contentType("application/json").content(d.stringify(body));
        var response=mvc.perform(request).andReturn().getResponse();String text=response.getContentAsString(StandardCharsets.UTF_8);assertEquals(expected,response.getStatus(),text);return d.object(text);
    }
    Map<String,Object> target(String store,String id,int version){return Map.of("storeId",store,"id",id,"version",version);}
    String status(String store,String service){return "/api/admin/stores/"+store+"/services/"+service+"/status";}
    Map<String,Object> raw(String store,String service){return d.one("SELECT * FROM store_service WHERE store_id=? AND service_id=?",store,service);}

    @Test void headquartersSeesEveryBranchWithPaginationAndFilters()throws Exception{
        var first=call(get("/api/admin/services?search=HQ验收&pageSize=1"),hq,null,200);
        assertEquals(3,first.get("total"));assertEquals(2,first.get("enabledTotal"));assertEquals(1,first.get("disabledTotal"));assertEquals(1,((List<?>)first.get("items")).size());
        var second=call(get("/api/admin/services?search=HQ验收&pageSize=1&page=2"),hq,null,200);assertNotEquals(first.get("items"),second.get("items"));
        var off=call(get("/api/admin/services?storeId=yuyao&enabled=false"),hq,null,200);assertEquals(1,off.get("total"));
        var item=d.object(((List<?>)off.get("items")).get(0));assertEquals("yuyao",item.get("storeId"));assertFalse(str(item,"storeName").isBlank());assertEquals("STORE",item.get("source"));
    }
    @Test void statusChangesOnlySwitchAndPreservesOwnershipMetadataAndOtherBranches()throws Exception{
        var before=d.object(raw("yuyao","first").get("profileJson"));var other=raw("bai-le-men","third");
        catalog.site(); // Warm the public cache before saving.
        call(put(status("yuyao","first")),hq,Map.of("enabled",false,"version",1),200);
        var after=d.object(raw("yuyao","first").get("profileJson"));before.put("enabled",false);assertEquals(before,after);assertEquals(other,raw("bai-le-men","third"));
        assertEquals(2,integer(raw("yuyao","first"),"revision",0));assertTrue(catalog.storeServices("yuyao",true).stream().noneMatch(row->"first".equals(row.get("id"))));
        assertTrue(catalog.collection(catalog.site(),"stores").stream().filter(row->"yuyao".equals(row.get("id"))).allMatch(row->catalog.collection(row,"services").stream().noneMatch(item->"first".equals(item.get("id")))));
        assertEquals(1,d.count("SELECT COUNT(*) FROM audit_log WHERE action='service.status' AND target_id='first'"));
    }
    @Test void atomicBulkChangesSeveralStoresAndRejectsStaleVersionsWithoutPartialUpdates()throws Exception{
        call(put("/api/admin/services/status"),hq,Map.of("enabled",false,"items",List.of(target("yuyao","first",1),target("bai-le-men","third",0))),409);
        assertTrue(bool(d.object(raw("yuyao","first").get("profileJson")),"enabled"));assertEquals(1,integer(raw("yuyao","first"),"revision",0));
        call(put("/api/admin/services/status"),hq,Map.of("enabled",false,"items",List.of(target("yuyao","first",1),target("bai-le-men","third",1))),200);
        assertFalse(bool(d.object(raw("yuyao","first").get("profileJson")),"enabled"));assertFalse(bool(d.object(raw("bai-le-men","third").get("profileJson")),"enabled"));
    }
    @Test void headquartersReadonlyAndDelegatedBranchRolesEnforceBothOperationAndScope()throws Exception{
        call(get("/api/admin/services"),reader,null,200);call(put(status("yuyao","first")),reader,Map.of("enabled",false,"version",1),403);
        call(put("/api/admin/services/status"),reader,Map.of("enabled",false,"items",List.of(target("yuyao","first",1))),403);
        call(get("/api/admin/services"),branch,null,403);call(put("/api/admin/services/status"),branch,Map.of("enabled",false,"items",List.of(target("yuyao","first",1))),403);
        call(put(status("bai-le-men","third")),branch,Map.of("enabled",false,"version",1),404);
        call(put(status("yuyao","first")),branchReader,Map.of("enabled",false,"version",1),403);
        call(put(status("yuyao","first")),branch,Map.of("enabled",false,"version",1),200);
    }
    @Test void cannotOverwriteWithStaleVersionOrTurnAnInvalidRequestIntoADownSwitch()throws Exception{
        call(put(status("yuyao","first")),hq,Map.of("enabled",false,"version",0),409);
        call(put(status("yuyao","first")),hq,Map.of("version",1),400);
        call(put(status("yuyao","first")),hq,Map.of("enabled","false","version",1),400);
        call(put("/api/admin/services/status"),hq,Map.of("enabled",false,"items",List.of(target("yuyao","first",1),target("yuyao","first",1))),400);
        call(get("/api/admin/services?pageSize=1000"),hq,null,400);call(get("/api/admin/services?enabled=anything"),hq,null,400);
        assertTrue(bool(d.object(raw("yuyao","first").get("profileJson")),"enabled"));
    }
    @Test void inheritedTemplateRemainsInItsBranchAndRespectsPublishedBrandDisable()throws Exception{
        var store=catalog.store("bai-le-men");var profile=d.object(store.get("profileJson"));profile.put("catalogMode","INHERIT");d.update("UPDATE store SET profile_json=? WHERE id='bai-le-men'",d.stringify(profile));
        var template=catalog.brandServices().stream().filter(row->bool(row,"enabled")).findFirst().orElseThrow();String service=str(template,"id");
        call(put(status("bai-le-men",service)),hq,Map.of("enabled",false,"version",0),200);assertFalse(bool(raw("bai-le-men",service),"custom"));
        var site=d.one("SELECT * FROM site_config WHERE id='brand'");var published=d.object(site.get("publishedJson"));catalog.collection(published,"services").stream().filter(row->service.equals(str(row,"id"))).forEach(row->row.put("enabled",false));
        try{d.update("UPDATE site_config SET published_json=? WHERE id='brand'",d.stringify(published));call(put(status("bai-le-men",service)),hq,Map.of("enabled",true,"version",1),409);}
        finally{d.update("UPDATE site_config SET published_json=? WHERE id='brand'",site.get("publishedJson"));catalog.invalidateSite();}
    }
}
