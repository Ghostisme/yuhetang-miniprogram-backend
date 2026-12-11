package com.yuwatang.reservation;

import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import static com.yuwatang.reservation.Data.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

@SpringBootTest(properties={
    "spring.datasource.url=jdbc:h2:mem:yht_desktop_alerts;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=15000",
    "spring.datasource.username=sa","spring.datasource.password=","app.mode=local",
    "app.data-dir=target/isolated-desktop-alerts","app.jwt-secret=isolated-desktop-alerts-test-only-secret-longer-than-32",
    "app.admin-password=DesktopFixtureOnly123","app.pms.enabled=false",
    "app.wechat.secret=","app.wechat.service-secret=","app.sms.secret-id=","app.sms.secret-key="
})
@AutoConfigureMockMvc @TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DesktopAlertsIntegrationTest {
    @Autowired Data d;@Autowired AuthService auth;@Autowired MockMvc mvc;@Autowired DesktopAlerts alerts;
    @Autowired NotificationChannels channels;@Autowired ScheduledAnnotationBeanPostProcessor scheduler;
    String hq,branch,operator;Map<String,Object> defaults;
    static final String BASE="/api/admin/desktop-notifications";
    @BeforeAll void prepare(){
        scheduler.destroy();defaults=new LinkedHashMap<>(alerts.effective());
        d.update("INSERT INTO app_role VALUES('desktop-operator','普通总部岗位','GLOBAL',FALSE)");
        d.update("INSERT INTO app_user VALUES(?,?,?,?,?,?,?,?)","desktop-operator","desktop-operator","普通总部岗位","fixture-hash",null,true,0,now());
        d.update("INSERT INTO user_role VALUES('desktop-operator','desktop-operator')");
        for(String p:List.of("notifications:read","notifications:write","roles:write","roles:read"))d.update("INSERT INTO role_permission VALUES('desktop-operator',?)",p);
    }
    @BeforeEach void reset(){
        var initial=new LinkedHashMap<>(defaults);initial.remove("revision");initial.remove("savedAt");
        d.update("UPDATE desktop_notification_config SET revision=0,config_json=?,saved_at=''",d.stringify(initial));
        d.update("DELETE FROM role_permission WHERE permission_code=?",DesktopAlerts.PERMISSION);
        d.update("INSERT INTO role_permission VALUES('hq',?)",DesktopAlerts.PERMISSION);
        hq=auth.token("hq","ADMIN",0);branch=auth.token("yuyao-manager","ADMIN",0);operator=auth.token("desktop-operator","ADMIN",0);
    }
    Map<String,Object> json(MockHttpServletRequestBuilder request,String token,Object body,int expected)throws Exception{
        if(token!=null)request.header("Authorization","Bearer "+token);
        if(body!=null)request.contentType("application/json").content(d.stringify(body));
        var response=mvc.perform(request).andReturn().getResponse();
        String text=response.getContentAsString(StandardCharsets.UTF_8);assertEquals(expected,response.getStatus(),text);return d.object(text);
    }
    Map<String,Object> draft(){return new LinkedHashMap<>(alerts.effective());}
    @Test void defaultsAndPermissionAreExplicit()throws Exception{
        var state=json(get(BASE),hq,null,200);assertEquals(0,integer(state,"revision",-1));
        assertEquals("叮咚，您有一条新的顾客预约消息，请尽快查看！",state.get("speechText"));
        assertEquals(List.of("appointment.created"),state.get("events"));
        assertEquals(1,d.count("SELECT COUNT(*) FROM role_permission WHERE permission_code=?",DesktopAlerts.PERMISSION));
        var permission=RbacPolicy.catalog(d).stream().filter(p->DesktopAlerts.PERMISSION.equals(p.get("code"))).findFirst().orElseThrow();
        assertTrue(bool(permission,"superAdminOnly"));
    }
    @Test void anonymousAndBranchCannotReadOrWriteConfiguration()throws Exception{
        json(get(BASE),null,null,401);json(put(BASE),null,draft(),401);
        json(get(BASE),branch,null,403);json(put(BASE),branch,draft(),403);
    }
    @Test void ordinaryHeadquartersCannotConfigureEvenWithManuallyInjectedPermission()throws Exception{
        json(get(BASE),operator,null,403);
        d.update("INSERT INTO role_permission VALUES('desktop-operator',?)",DesktopAlerts.PERMISSION);
        json(get(BASE),operator,null,403);json(put(BASE),operator,draft(),403);
    }
    @Test void superAdminAlsoNeedsIndependentPermission()throws Exception{
        d.update("DELETE FROM role_permission WHERE role_id='hq' AND permission_code=?",DesktopAlerts.PERMISSION);
        json(get(BASE),hq,null,403);json(put(BASE),hq,draft(),403);
    }
    @Test void runtimeConfigurationIsReadableButNotWritableByReceivers()throws Exception{
        json(get(BASE+"/effective"),branch,null,200);json(get(BASE+"/effective"),operator,null,200);
        d.update("DELETE FROM role_permission WHERE role_id='desktop-operator' AND permission_code='notifications:read'");
        json(get(BASE+"/effective"),operator,null,403);
    }
    @Test void configurationUsesRevisionAndAuditWithoutAffectingWalletsOrOtherChannels()throws Exception{
        int wallets=d.count("SELECT COUNT(*) FROM member_wallet"),outbox=d.count("SELECT COUNT(*) FROM notification_outbox");
        var input=draft();input.put("enabled",false);input.put("sound","soft-alarm");input.put("volume",35);input.put("speechText","叮咚，新的{消息类型}，请查看。");
        var result=json(put(BASE),hq,input,200);assertEquals(1,integer(result,"revision",-1));assertFalse(bool(result,"enabled"));
        json(put(BASE),hq,input,409);
        assertEquals(wallets,d.count("SELECT COUNT(*) FROM member_wallet"));assertEquals(outbox,d.count("SELECT COUNT(*) FROM notification_outbox"));
        assertEquals(1,d.count("SELECT COUNT(*) FROM audit_log WHERE action='desktop-notifications.save' AND detail LIKE '%版本=1%'"));
        assertFalse(d.stringify(d.rows("SELECT detail FROM audit_log WHERE action='desktop-notifications.save'")).contains("叮咚"));
        var summary=json(get("/api/admin/inbox/summary"),hq,null,200);
        assertFalse(bool(d.object(summary.get("desktopAlerts")),"enabled"));assertTrue(summary.containsKey("items"));
    }
    @Test void invalidFlagsVolumesSoundsAndEventsAreRejectedAtomically()throws Exception{
        for(Object bad:List.of(-1,101,12.5,"50")){var input=draft();input.put("volume",bad);json(put(BASE),hq,input,400);}
        for(String field:List.of("enabled","desktopEnabled","soundEnabled","speechEnabled")){var input=draft();input.put(field,"true");json(put(BASE),hq,input,400);}
        var input=draft();input.put("sound","https://external.example/test.mp3");json(put(BASE),hq,input,400);
        for(var bad:List.of(List.of(),List.of("unknown"),List.of("appointment.created","appointment.created"))){input=draft();input.put("events",bad);json(put(BASE),hq,input,400);}
        assertEquals(0,integer(alerts.effective(),"revision",-1));
    }
    @Test void emptyLongAndControlCharacterSpeechIsRejected()throws Exception{
        for(String bad:List.of(" ","长".repeat(181),"换\n行","隐\u0000藏")){var input=draft();input.put("speechText",bad);json(put(BASE),hq,input,400);}
    }
    @Test void reservedPermissionCannotBeAssignedToCustomOrBranchRoles(){
        for(String scope:List.of("GLOBAL","STORE"))assertThrows(org.springframework.web.server.ResponseStatusException.class,
                ()->RbacPolicy.normalize(d,List.of(DesktopAlerts.PERMISSION),scope));
    }
    @Test void ordinaryStaffCannotChangePcChannelButCanPreserveItsCurrentValue(){
        var actor=new Admin("desktop-operator","普通总部岗位","",Set.of("desktop-operator"),Set.of("notifications:write"),true);
        String store=str(d.rows("SELECT id FROM store ORDER BY id").get(0),"id");
        var input=new LinkedHashMap<>(channels.get(store));input.put("pcEnabled",!bool(input,"pcEnabled"));
        assertThrows(org.springframework.web.server.ResponseStatusException.class,()->channels.save(actor,input));
        input.put("pcEnabled",bool(channels.get(store),"pcEnabled"));assertNotNull(channels.save(actor,input));
    }
}
