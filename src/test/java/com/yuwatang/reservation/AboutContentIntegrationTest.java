package com.yuwatang.reservation;

import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import static com.yuwatang.reservation.Data.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

@SpringBootTest(properties={
    "spring.datasource.url=jdbc:h2:mem:yht_about_content;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
    "spring.datasource.username=sa","spring.datasource.password=",
    "app.mode=local","app.data-dir=target/isolated-about-content-test-data",
    "app.jwt-secret=about-content-tests-only-secret-more-than-32-characters",
    "app.admin-password=Yht@9800dev","app.pms.enabled=false",
    "app.wechat.app-id=","app.wechat.secret=","app.wechat.service-app-id=","app.wechat.service-secret=",
    "app.sms.secret-id=","app.sms.secret-key="
})
@AutoConfigureMockMvc @TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AboutContentIntegrationTest {
    @Autowired MockMvc mvc; @Autowired Data d; @Autowired AuthService auth;
    @Autowired CatalogService catalog; @Autowired ScheduledAnnotationBeanPostProcessor scheduler;
    Map<String,Object> original; List<Map<String,Object>> permissions;

    @BeforeAll void remember(){scheduler.destroy();original=d.one("SELECT * FROM site_config WHERE id='brand'");permissions=d.rows("SELECT * FROM role_permission");}
    @BeforeEach void reset(){
        var legacy=d.object(original.get("publishedJson"));legacy.remove("about");
        d.update("UPDATE site_config SET revision=?,draft_json=?,published_json=? WHERE id='brand'",original.get("revision"),d.stringify(legacy),d.stringify(legacy));
        d.update("DELETE FROM role_permission");for(var permission:permissions)d.update("INSERT INTO role_permission VALUES(?,?)",permission.get("roleId"),permission.get("permissionCode"));
        catalog.invalidateSite();
    }
    String token(String user){return auth.token(user,"ADMIN",integer(d.one("SELECT token_version FROM app_user WHERE id=?",user),"tokenVersion",0));}
    Map<String,Object> send(MockHttpServletRequestBuilder request,String user,Object body,int status)throws Exception{
        if(user!=null)request.header("Authorization","Bearer "+token(user));
        if(body!=null)request.contentType("application/json").content(d.stringify(body));
        var result=mvc.perform(request).andReturn().getResponse();var text=result.getContentAsString(StandardCharsets.UTF_8);
        assertEquals(status,result.getStatus(),text);return text.isBlank()?Map.of():d.object(text);
    }
    Map<String,Object> draft()throws Exception{return send(get("/api/admin/content"),"hq",null,200);}
    Map<String,Object> save(Map<String,Object> input,boolean publish)throws Exception{return send(put("/api/admin/content/"+(publish?"publish":"draft")),"hq",input,200);}
    String image(Map<String,Object> site){return str(d.object(site.get("about")),"image");}
    String hero(Map<String,Object> site){return str(d.object(site.get("hero")),"image");}
    void home(Map<String,Object> site,String image){var hero=d.object(site.get("hero"));hero.put("image",image);site.put("hero",hero);}

    @Test void legacyReadAddsAnIndependentDefaultWithoutWritingDatabase()throws Exception{
        var before=d.one("SELECT * FROM site_config WHERE id='brand'");var read=draft();
        assertEquals(hero(read),image(read));assertEquals(hero(catalog.site()),image(catalog.site()));
        assertEquals(before,d.one("SELECT * FROM site_config WHERE id='brand'"));
    }
    @Test void draftAndPublishKeepHomeGalleryAndBusinessRecordsUnchanged()throws Exception{
        var initial=draft();var originalGallery=initial.get("galleryGroups");var originalHero=initial.get("hero");
        var stores=d.rows("SELECT * FROM store");var assets=d.rows("SELECT * FROM asset");var customers=d.rows("SELECT * FROM customer_profile");
        initial.put("about",Map.of("image","/uploads/independent-about.jpg"));initial.put("brandStory","独立品牌介绍\n第二段");
        var saved=save(initial,false);
        assertEquals("/uploads/independent-about.jpg",image(draft()));assertNotEquals(image(saved),image(catalog.site()));
        var published=save(saved,true);
        assertEquals(image(published),image(catalog.site()));assertEquals("独立品牌介绍\n第二段",catalog.site().get("brandStory"));
        assertEquals(originalHero,catalog.site().get("hero"));assertEquals(originalGallery,catalog.site().get("galleryGroups"));
        assertEquals(stores,d.rows("SELECT * FROM store"));assertEquals(assets,d.rows("SELECT * FROM asset"));assertEquals(customers,d.rows("SELECT * FROM customer_profile"));
    }
    @Test void oldAdminChangingHomeDoesNotChangeTheLegacyAboutCover()throws Exception{
        var input=draft();var oldImage=image(input);input.remove("about");home(input,"/media/new-home.webp");
        var saved=save(input,true);assertEquals(oldImage,image(saved));assertEquals("/media/new-home.webp",hero(saved));assertEquals(oldImage,image(catalog.site()));
    }
    @Test void oldAdminOmissionPreservesExistingIndependentImage()throws Exception{
        var input=draft();input.put("about",Map.of("image","/uploads/brand-photo.jpg"));var saved=save(input,false);
        saved.remove("about");home(saved,"/media/another-home.webp");
        assertEquals("/uploads/brand-photo.jpg",image(save(saved,true)));
    }
    @Test void explicitEmptyStaysEmptyAcrossPublishReloadAndOldAdminSave()throws Exception{
        var input=draft();input.put("about",Map.of("image",""));var saved=save(input,true);
        assertEquals("",image(catalog.site()));assertEquals("",image(draft()));
        saved.remove("about");home(saved,"/media/new-home.webp");assertEquals("",image(save(saved,true)));
    }
    @Test void malformedOrUnsafeCoversFailAtomically()throws Exception{
        for(Object invalid:Arrays.asList(null,"/media/cover.jpg",List.of(),Map.of(),Map.of("image",7),Map.of("image","x".repeat(301)),Map.of("image","https://untrusted.test/cover.jpg"),Map.of("image","/uploads/../secret"),Map.of("image","/uploads/one\\two.jpg"))){
            var before=d.one("SELECT * FROM site_config WHERE id='brand'");var input=draft();input.put("about",invalid);
            send(put("/api/admin/content/draft"),"hq",input,400);assertEquals(before,d.one("SELECT * FROM site_config WHERE id='brand'"));
        }
    }
    @Test void trimsPathAndDropsUnknownFields()throws Exception{
        var input=draft();input.put("about",Map.of("image","  /uploads/brand-photo.jpg  ","adminOnly","ignored"));
        assertEquals(Map.of("image","/uploads/brand-photo.jpg"),save(input,false).get("about"));
    }
    @Test void publishChangesPublicEtagAndStaleEditsCannotOverwriteIt()throws Exception{
        var previous=mvc.perform(get("/api/site")).andReturn().getResponse().getHeader("ETag");
        var input=draft();input.put("about",Map.of("image","/uploads/new-brand.jpg"));save(input,true);
        var result=mvc.perform(get("/api/site").header("If-None-Match",previous)).andReturn().getResponse();
        assertEquals(200,result.getStatus());assertNotEquals(previous,result.getHeader("ETag"));
        send(put("/api/admin/content/publish"),"hq",input,409);assertEquals("/uploads/new-brand.jpg",image(catalog.site()));
    }
    @Test void storePreviewSeesOnlyPublishedAboutAndCannotChangeIt()throws Exception{
        if(d.count("SELECT COUNT(*) FROM role_permission WHERE role_id='manager' AND permission_code='content:read'")==0)d.update("INSERT INTO role_permission VALUES('manager','content:read')");
        var published=image(catalog.site());var input=draft();input.put("about",Map.of("image","/uploads/private-draft.jpg"));var saved=save(input,false);
        assertEquals(published,image(send(get("/api/admin/content"),"yuyao-manager",null,200)));
        send(put("/api/admin/content/draft"),"yuyao-manager",saved,403);send(put("/api/admin/content/publish"),"yuyao-manager",saved,403);
        assertEquals("/uploads/private-draft.jpg",image(draft()));
    }
    @Test void publishOnlyRoleCannotInjectAnAboutImageInRequest()throws Exception{
        var input=draft();input.put("about",Map.of("image","/uploads/approved.jpg"));var saved=save(input,false);
        d.update("DELETE FROM role_permission WHERE role_id='hq' AND permission_code='content:write'");
        saved.put("about",Map.of("image","/uploads/forged.jpg"));
        send(put("/api/admin/content/draft"),"hq",saved,403);
        assertEquals("/uploads/approved.jpg",image(save(saved,true)));
    }
    @Test void editorNeedsPublishPermissionAndUnauthenticatedCannotReadDraft()throws Exception{
        var input=draft();input.put("about",Map.of("image","/uploads/editor.jpg"));
        d.update("DELETE FROM role_permission WHERE role_id='hq' AND permission_code='content:publish'");
        var saved=save(input,false);send(put("/api/admin/content/publish"),"hq",saved,403);
        send(get("/api/admin/content"),null,null,401);send(put("/api/admin/content/publish"),null,saved,401);
    }
}
