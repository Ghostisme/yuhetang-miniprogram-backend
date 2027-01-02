package com.yuwatang.reservation;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import static com.yuwatang.reservation.Data.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/** All names are invented fixtures. */
@SpringBootTest(properties={
    "spring.datasource.url=jdbc:h2:mem:yht_lottery;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=15000",
    "spring.datasource.username=sa","spring.datasource.password=","app.mode=local",
    "app.data-dir=target/isolated-lottery","app.jwt-secret=isolated-lottery-test-only-secret-longer-than-32",
    "app.admin-password=LotteryFixtureOnly123","app.pms.enabled=false","app.admission.writes=64",
    "app.wechat.app-id=","app.wechat.secret=","app.wechat.service-secret=","app.sms.secret-id=","app.sms.secret-key="
})
@AutoConfigureMockMvc @TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LotteryIntegrationTest {
    @Autowired Data d;@Autowired AuthService auth;@Autowired MockMvc mvc;
    static final String BASE="/api/admin/lottery/events",PIXEL="data:image/png;base64,iVBORw0KGgo=";
    String hq,branch,host,id,scene;
    @BeforeAll void accounts(){
        d.update("INSERT INTO app_role VALUES('lottery-host','抽奖主持','GLOBAL',FALSE)");
        d.update("INSERT INTO app_user VALUES(?,?,?,?,?,?,?,?)","lottery-host","lottery-host","抽奖主持","fixture-hash",null,true,0,now());
        d.update("INSERT INTO user_role VALUES('lottery-host','lottery-host')");
        for(String p:List.of("lottery:read","lottery:write"))d.update("INSERT INTO role_permission VALUES('lottery-host',?)",p);
        hq=auth.token("hq","ADMIN",0);branch=auth.token("yuyao-manager","ADMIN",0);host=auth.token("lottery-host","ADMIN",0);
    }
    @BeforeEach void event()throws Exception{
        var created=call(post(BASE),hq,Map.of("title","测试年会"),200);id=str(created,"id");scene=str(created,"scene");
    }
    String raw(MockHttpServletRequestBuilder request,String token,Object body,int expected)throws Exception{
        if(token!=null)request.header("Authorization","Bearer "+token);
        if(body!=null)request.contentType("application/json").content(d.stringify(body));
        var response=mvc.perform(request).andReturn().getResponse();String text=response.getContentAsString(StandardCharsets.UTF_8);
        assertEquals(expected,response.getStatus(),text);return text;
    }
    Map<String,Object> call(MockHttpServletRequestBuilder request,String token,Object body,int expected)throws Exception{return d.object(raw(request,token,body,expected));}
    List<Map<String,Object>> rows(Map<String,Object> value,String key){return ((List<?>)value.get(key)).stream().map(d::object).toList();}
    String customer(String name){return str(auth.customerSession("lottery:"+id+":"+name,true),"token");}
    static Map<String,Object> person(String name,Object... extra){var row=new LinkedHashMap<String,Object>(Map.of("dept","测试店","name",name));for(int i=0;i<extra.length;i+=2)row.put((String)extra[i],extra[i+1]);return row;}
    static Map<String,Object> prize(String code,int total,int batch){return new LinkedHashMap<>(Map.of("code",code,"name","奖品"+code,"total",total,"batch",batch));}
    Map<String,Object> load(int people)throws Exception{
        var list=IntStream.range(0,people).mapToObj(i->person("员工"+i)).toList();
        return call(post(BASE+"/"+id+"/import"),hq,Map.of("participants",list,"prizes",List.of(prize("p1",3,2),prize("p2",2,2))),200);
    }
    void open(boolean requireSign)throws Exception{int revision=integer(call(get(BASE+"/"+id),hq,null,200),"revision",-1);call(put(BASE+"/"+id),hq,Map.of("revision",revision,"signInOpen",true,"requireSignIn",requireSign),200);}
    String personId(Map<String,Object> state,String name){return str(rows(state,"participants").stream().filter(p->name.equals(p.get("name"))).findFirst().orElseThrow(),"id");}
    String prizeId(Map<String,Object> state,String code){return str(rows(state,"prizes").stream().filter(p->code.equals(p.get("code"))).findFirst().orElseThrow(),"id");}
    Map<String,Object> draw(String token,String prize,String request,int expected)throws Exception{return call(post(BASE+"/"+id+"/draw"),token,Map.of("prizeId",prize,"requestId",request),expected);}

    @Test void onlyAuthorizedHeadquartersAccountsSeeRulesAndNoPublicResponseRevealsThem()throws Exception{
        call(post(BASE+"/"+id+"/import"),hq,Map.of("participants",List.of(person("员工甲","weight",0,"tags",List.of("暗号标签"),"hireDate","2026-05-01"),person("员工乙")),
            "prizes",List.of(prize("p1",1,1)),"rules",List.of(Map.of("name","暗号规则","enabled",true,"match","TAG","value","暗号标签","effect","EXCLUDE_PRIZES","prizes",List.of("p1")))),200);
        open(true);
        raw(get(BASE+"/"+id),null,null,401);raw(get(BASE+"/"+id),branch,null,403);raw(get(BASE+"/"+id),customer("x"),null,401);
        String wx=customer("甲");var state=call(get(BASE+"/"+id),hq,null,200);String first=personId(state,"员工甲");
        var visible=new ArrayList<String>();
        visible.add(raw(get(BASE+"/"+id),host,null,200));visible.add(raw(get(BASE+"/"+id+"/stage"),host,null,200));
        visible.add(raw(post("/api/me/lottery/"+scene+"/sign"),wx,Map.of("participantId",first),200));
        visible.add(raw(get("/api/lottery/"+scene),null,null,200));visible.add(raw(get("/api/me/lottery/"+scene),wx,null,200));
        visible.add(raw(get("/api/me/lottery/"+scene+"/people").param("dept","测试店"),wx,null,200));
        visible.add(d.stringify(d.rows("SELECT * FROM audit_log WHERE action LIKE 'lottery.%'")));
        for(String text:visible)for(String secret:List.of("暗号","weight","hireDate","reserved","drawable\":false","rule_json"))assertFalse(text.contains(secret),secret+" in "+text);
        raw(put(BASE+"/"+id+"/rules"),host,Map.of("revision",0),403);raw(post(BASE+"/"+id+"/simulate"),host,Map.of(),403);
        raw(put(BASE+"/"+id+"/participants"),host,person("员工乙","weight",0),403);
        raw(put(BASE+"/"+id+"/prizes"),host,Map.of("code","p1","name","奖品","total",1,"batch",1,"rule",Map.of()),403);
        call(put(BASE+"/"+id+"/participants"),host,person("员工甲","label","9号"),200);
        assertEquals(0,integer(rows(call(get(BASE+"/"+id),hq,null,200),"participants").stream().filter(p->first.equals(p.get("id"))).findFirst().orElseThrow(),"weight",-1));
    }
    @Test void onlySignedEligiblePeopleWinAndRetriesDoNotDrawTwice()throws Exception{
        var state=load(6);open(true);String p1=prizeId(state,"p1");
        assertEquals("还没有人签到，请先开放签到。",draw(hq,p1,"request-none",409).get("message"));
        String zero=personId(state,"员工0"),one=personId(state,"员工1"),two=personId(state,"员工2");
        int revision=integer(call(get(BASE+"/"+id),hq,null,200),"revision",-1);
        call(put(BASE+"/"+id+"/rules"),hq,Map.of("revision",revision,"weights",Map.of(zero,0)),200);
        call(put(BASE+"/"+id+"/rules"),hq,Map.of("revision",revision),409);
        for(String person:List.of(zero,one,two))call(put(BASE+"/"+id+"/participants/"+person+"/sign"),host,Map.of("signed",true),200);
        var result=draw(host,p1,"request-first",200);var names=rows(result,"winners").stream().map(w->str(w,"participantId")).collect(Collectors.toSet());
        assertEquals(Set.of(one,two),names);
        var retry=draw(host,p1,"request-first",200);assertEquals(result.get("drawId"),retry.get("drawId"));assertEquals(2,d.count("SELECT COUNT(*) FROM lottery_win WHERE event_id=?",id));
        draw(host,p1,"request-second",409);
        var win=rows(result,"winners").get(0);call(post(BASE+"/"+id+"/winners/"+win.get("id")+"/void"),host,null,200);
        draw(host,p1,"request-third",409);
        assertEquals(win.get("participantId"),rows(draw(host,prizeId(state,"p2"),"request-other",200),"winners").get(0).get("participantId"));
        raw(post(BASE+"/"+id+"/reset"),host,Map.of("scope","WINS","confirm",""),400);
        var cleared=call(post(BASE+"/"+id+"/reset"),host,Map.of("scope","WINS","confirm","清空"),200);
        assertTrue(rows(cleared,"winners").isEmpty());assertEquals(3,rows(cleared,"participants").stream().filter(p->bool(p,"signed")).count());
        cleared=call(post(BASE+"/"+id+"/reset"),host,Map.of("scope","ALL","confirm","清空"),200);assertEquals(0,rows(cleared,"participants").stream().filter(p->bool(p,"signed")).count());
    }
    @Test void wechatCheckInBindsOnePersonAndHandlesPeopleNotOnTheList()throws Exception{
        var state=load(3);String zero=personId(state,"员工0"),one=personId(state,"员工1"),path="/api/me/lottery/"+scene;String a=customer("a"),b=customer("b"),c=customer("c");
        raw(post(path+"/sign"),a,Map.of("participantId",zero),409);raw(get(path+"/people").param("dept","测试店"),a,null,409);open(true);
        raw(get(path),null,null,401);assertEquals(3,rows(call(get(path+"/people").param("q","员工"),a,null,200),"items").size());
        assertEquals(0,rows(call(get(path+"/people").param("q","%"),a,null,200),"items").size());
        assertEquals("员工0",d.object(call(post(path+"/sign"),a,Map.of("participantId",zero),200).get("person")).get("name"));
        call(post(path+"/sign"),a,Map.of("participantId",zero),200);raw(post(path+"/sign"),a,Map.of("participantId",one),409);raw(post(path+"/sign"),b,Map.of("participantId",zero),409);
        call(put(BASE+"/"+id+"/participants/"+one+"/sign"),hq,Map.of("signed",true),200);call(post(path+"/sign"),b,Map.of("participantId",one),200);
        assertTrue(bool(call(post(path+"/register"),c,Map.of("name","临时嘉宾","dept","来宾"),200),"walkin"));call(post(path+"/register"),c,Map.of("name","临时嘉宾二"),200);
        var walkins=rows(call(get(BASE+"/"+id),hq,null,200),"walkins");assertEquals(1,walkins.size());
        call(put(BASE+"/"+id+"/walkins/"+walkins.get(0).get("id")),hq,Map.of("participantId",personId(state,"员工2")),200);
        assertEquals("员工2",d.object(call(get(path),c,null,200).get("person")).get("name"));
        assertEquals(3,integer(call(get("/api/lottery/"+scene),null,null,200),"signed",0));raw(get("/api/lottery/unknown"),null,null,404);
    }
    @Test void webPageChecksInWithoutWechatAndOpensNothingElse()throws Exception{
        var state=load(3);String zero=personId(state,"员工0"),one=personId(state,"员工1"),path="/api/lottery/"+scene;
        raw(post("/api/lottery/unknown/session"),null,null,404);raw(get(path+"/mine"),null,null,401);raw(get(path+"/mine"),customer("wx"),null,401);raw(get(path+"/mine"),hq,null,401);
        String a=str(call(post(path+"/session"),null,null,200),"token"),b=str(call(post(path+"/session"),null,null,200),"token"),c=str(call(post(path+"/session"),null,null,200),"token");
        raw(post(path+"/sign"),a,Map.of("participantId",zero),409);open(true);
        assertNull(call(get(path+"/mine"),a,null,200).get("person"));assertEquals(3,rows(call(get(path+"/people").param("dept","测试店"),a,null,200),"items").size());
        raw(post(path+"/sign"),a,Map.of(),400);
        int identities=d.count("SELECT COUNT(*) FROM customer_identity");
        // Check-in stays open while the mini program itself is under construction.
        var mode=new LinkedHashMap<String,Object>(LaunchMode.defaults());mode.put("enabled",true);
        d.update("DELETE FROM app_setting WHERE setting_key=?",LaunchMode.KEY);d.update("INSERT INTO app_setting VALUES(?,?)",LaunchMode.KEY,d.stringify(mode));
        try{
            raw(post("/api/me/lottery/"+scene+"/sign"),customer("wx"),Map.of("participantId",zero),423);
            assertEquals("员工0",d.object(call(post(path+"/sign"),a,Map.of("participantId",zero),200).get("person")).get("name"));
        }finally{d.update("DELETE FROM app_setting WHERE setting_key=?",LaunchMode.KEY);}
        call(post(path+"/sign"),a,Map.of("participantId",zero),200);
        assertEquals("这部手机已签到，每部手机只能为一人签到。",call(post(path+"/sign"),a,Map.of("participantId",one),409).get("message"));
        raw(post(path+"/sign"),b,Map.of("participantId",zero),409);
        assertTrue(bool(call(post(path+"/register"),b,Map.of("name","临时嘉宾","dept","来宾"),200),"walkin"));
        var walkin=rows(call(get(BASE+"/"+id),hq,null,200),"walkins").get(0);
        call(put(BASE+"/"+id+"/walkins/"+walkin.get("id")),hq,Map.of("participantId",one),200);
        assertEquals("员工1",d.object(call(get(path+"/mine"),b,null,200).get("person")).get("name"));
        draw(hq,prizeId(state,"p1"),"web-draw",200);assertEquals(1,rows(call(get(path+"/mine"),a,null,200),"wins").size());
        raw(get("/api/me/appointments"),c,null,401);raw(get("/api/me/lottery/"+scene),c,null,401);raw(get(BASE),c,null,401);
        assertEquals(identities,d.count("SELECT COUNT(*) FROM customer_identity"),"web check-in must not create customers");
    }
    @Test void importPreservesSignInAndProbabilityAndRejectsInvalidRules()throws Exception{
        var state=call(post(BASE+"/"+id+"/import"),hq,Map.of("participants",List.of(person("员工甲","weight",30,"avatar",PIXEL),person("员工乙")),"prizes",List.of(prize("p1",1,1))),200);
        String first=personId(state,"员工甲");call(put(BASE+"/"+id+"/participants/"+first+"/sign"),hq,Map.of("signed",true),200);
        state=call(post(BASE+"/"+id+"/import"),hq,Map.of("participants",List.of(person("员工甲","label","2号")),"disableMissing",true),200);
        var kept=rows(state,"participants").stream().filter(p->first.equals(p.get("id"))).findFirst().orElseThrow();
        assertEquals(30,integer(kept,"weight",0));assertTrue(bool(kept,"signed"));assertTrue(bool(kept,"hasAvatar"));assertEquals("2号",kept.get("label"));
        assertEquals(1,rows(state,"participants").stream().filter(p->bool(p,"enabled")).count());
        assertEquals("image/png",mvc.perform(get("/api/lottery-avatars/"+first)).andReturn().getResponse().getContentType());
        raw(post(BASE+"/"+id+"/import"),hq,Map.of("participants",List.of(person("重复"),person("重复"))),400);assertEquals(0,d.count("SELECT COUNT(*) FROM lottery_participant WHERE event_id=? AND name='重复'",id));
        raw(post(BASE+"/"+id+"/import"),hq,Map.of("rules",List.of(Map.of("name","错误","enabled",true,"match","TAG","value","x","effect","ONLY_PRIZES","prizes",List.of("missing")))),400);
        var ruled=prize("p1",1,1);ruled.put("rule",Map.of("reserved",List.of("测试店|不存在")));raw(post(BASE+"/"+id+"/import"),hq,Map.of("prizes",List.of(ruled)),400);
        raw(put(BASE+"/"+id+"/participants"),hq,person("员工丙","avatar","data:image/svg+xml;base64,PHN2Zz4="),400);
    }
    @Test void simulationReportsOddsWithoutSavingAnything()throws Exception{
        var state=load(5);String zero=personId(state,"员工0");int revision=integer(state,"revision",0);
        call(put(BASE+"/"+id+"/rules"),hq,Map.of("revision",revision,"weights",Map.of(zero,0)),200);
        var result=call(post(BASE+"/"+id+"/simulate"),hq,Map.of("rounds",100),200);var chances=d.object(result.get("chances"));
        assertEquals(0.0,((Number)chances.get(zero)).doubleValue());assertEquals(4,chances.values().stream().filter(v->((Number)v).doubleValue()==100.0).count());
        assertEquals(0,d.count("SELECT COUNT(*) FROM lottery_win WHERE event_id=?",id));raw(post(BASE+"/"+id+"/simulate"),hq,Map.of("rounds",5000),400);
    }
    @Test void concurrentCheckInsAndDrawsStayConsistent()throws Exception{
        var state=load(40);open(true);var people=rows(state,"participants").stream().map(p->str(p,"id")).toList();var tokens=IntStream.range(0,40).mapToObj(i->customer("c"+i)).toList();
        var workers=Executors.newFixedThreadPool(16);
        try{
            var signs=new ArrayList<Future<Integer>>();for(int i=0;i<40;i++){int n=i;signs.add(workers.submit(()->mvc.perform(post("/api/me/lottery/"+scene+"/sign").header("Authorization","Bearer "+tokens.get(n)).contentType("application/json").content(d.stringify(Map.of("participantId",people.get(n))))).andReturn().getResponse().getStatus()));}
            for(var result:signs)assertEquals(200,result.get());
            assertEquals(40,d.count("SELECT COUNT(DISTINCT sign_seq) FROM lottery_participant WHERE event_id=? AND signed_at IS NOT NULL",id));
            String p1=prizeId(state,"p1");var draws=new ArrayList<Future<Integer>>();for(int i=0;i<8;i++){int n=i;draws.add(workers.submit(()->mvc.perform(post(BASE+"/"+id+"/draw").header("Authorization","Bearer "+hq).contentType("application/json").content(d.stringify(Map.of("prizeId",p1,"requestId","parallel-"+n)))).andReturn().getResponse().getStatus()));}
            for(var result:draws)assertTrue(Set.of(200,409).contains(result.get()));
            assertEquals(3,d.count("SELECT COUNT(DISTINCT participant_id) FROM lottery_win WHERE event_id=?",id));assertEquals(3,d.count("SELECT COUNT(*) FROM lottery_win WHERE event_id=?",id));
        }finally{workers.shutdownNow();}
    }
}
