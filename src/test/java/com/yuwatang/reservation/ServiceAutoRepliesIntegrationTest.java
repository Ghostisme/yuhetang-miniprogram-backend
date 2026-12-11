package com.yuwatang.reservation;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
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
    "spring.datasource.url=jdbc:h2:mem:yht_auto_replies;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=15000",
    "spring.datasource.username=sa","spring.datasource.password=","app.mode=local",
    "app.data-dir=target/isolated-auto-replies","app.jwt-secret=isolated-auto-reply-secret-more-than-32-characters",
    "app.admin-password=Yht@9800dev","app.pms.enabled=false",
    "app.wechat.app-id=wxce054e18303efb8a","app.wechat.secret=",
    "app.wechat.service-app-id=wxf9ad4dfd7684097a","app.wechat.service-secret=",
    "app.wechat.service-message-token=AutoReplyFixture","app.wechat.service-message-aes-key=abcdefghijklmnopqrstuvwxyz0123456789ABCDEFG",
    "app.wechat.service-message-allow-plaintext=true","app.public-url=https://test.example",
    "app.wechat.customer-template=","app.wechat.service-template=","app.sms.secret-id=","app.sms.secret-key="
})
@AutoConfigureMockMvc @TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ServiceAutoRepliesIntegrationTest {
    @Autowired Data d;@Autowired AuthService auth;@Autowired MockMvc mvc;@Autowired ServiceAutoReplies replies;
    @Autowired MemberServiceMessages messages;@Autowired ScheduledAnnotationBeanPostProcessor scheduler;
    String hq,branch;static final String BASE="/api/admin/service-replies";
    @BeforeAll void noJobs(){scheduler.destroy();}
    Map<String,Object> config(){return new LinkedHashMap<>(Map.of("enabled",true,"welcome",Map.of("enabled",true,"content","您好，欢迎关注。"),"fallback",Map.of("enabled",true,"content","收到您的消息，我们会尽快回复。"),"rules",List.of()));}
    Map<String,Object> rule(String id,String kind,String match,String word,String answer){return new LinkedHashMap<>(Map.of("id",id,"name","规则"+id,"enabled",true,"kind",kind,"match",match,"keywords",List.of(word),"content",answer));}
    @BeforeEach void reset(){
        d.update("UPDATE wechat_service_reply_config SET revision=0,config_json=?,saved_at=''",d.stringify(config()));
        d.update("DELETE FROM wechat_service_reply_event");d.update("DELETE FROM member_service_receipt");messages.limits.invalidateAll();
        for(String permission:List.of("service-replies:read","service-replies:write")){
            d.update("DELETE FROM role_permission WHERE role_id IN ('hq','manager') AND permission_code=?",permission);d.update("INSERT INTO role_permission VALUES('hq',?)",permission);
        }
        hq=auth.token("hq","ADMIN",0);branch=auth.token("yuyao-manager","ADMIN",0);
    }
    Map<String,Object> json(MockHttpServletRequestBuilder request,String token,Object body,int status)throws Exception{
        if(token!=null)request.header("Authorization","Bearer "+token);
        if(body!=null)request.contentType("application/json").content(d.stringify(body));
        var response=mvc.perform(request).andReturn().getResponse();String text=response.getContentAsString(StandardCharsets.UTF_8);assertEquals(status,response.getStatus(),text);return d.object(text);
    }
    Map<String,Object> save(Map<String,Object> config,int version,int expected)throws Exception{return json(put(BASE),hq,Map.of("config",config,"revision",version),expected);}
    String signature(String...parts)throws Exception{var values=new ArrayList<>(List.of(parts));Collections.sort(values);return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(String.join("",values).getBytes(StandardCharsets.UTF_8)));}
    String xml(String type,String content,String event,String eventKey,String id){return "<xml><ToUserName>gh_fixture</ToUserName><FromUserName>oa_customer</FromUserName><CreateTime>"+id+"</CreateTime><MsgType>"+type+"</MsgType><MsgId>"+id+"</MsgId><Content>"+MemberServiceMessages.cdata(content)+"</Content><Event>"+event+"</Event><EventKey>"+eventKey+"</EventKey></xml>";}
    String callback(String original,boolean encrypted)throws Exception{
        String ts=Long.toString(Instant.now().getEpochSecond()),nonce="fixture-nonce",body=original;
        var request=post("/api/wechat/service/messages").queryParam("timestamp",ts).queryParam("nonce",nonce).contentType("application/xml");
        if(encrypted){var envelope=messages.codec.parse(messages.codec.encryptedReply(original));String cipher=str(envelope,"Encrypt");body="<xml><Encrypt>"+cipher+"</Encrypt></xml>";request.queryParam("msg_signature",signature("AutoReplyFixture",ts,nonce,cipher));}
        else request.queryParam("signature",signature("AutoReplyFixture",ts,nonce));
        var response=mvc.perform(request.content(body)).andReturn().getResponse();String answer=response.getContentAsString(StandardCharsets.UTF_8);assertEquals(200,response.getStatus(),answer);
        if(encrypted&&!answer.equals("success")){var envelope=messages.codec.parse(answer);messages.codec.verify(str(envelope,"MsgSignature"),str(envelope,"TimeStamp"),str(envelope,"Nonce"),str(envelope,"Encrypt"));return messages.codec.decrypt(str(envelope,"Encrypt"));}return answer;
    }
    @Test void stateHasConfigurationButNeverSecretsAndFreshRolesIncludeIndependentPermission()throws Exception{
        var state=json(get(BASE),hq,null,200);assertEquals(0,integer(state,"revision",-1));assertTrue(bool(state,"callbackConfigured"));assertEquals("https://test.example/api/wechat/service/messages",state.get("callbackUrl"));assertFalse(d.stringify(state).contains("AutoReplyFixture"));assertFalse(d.stringify(state).contains("abcdefghijklmnopqrstuvwxyz"));
        assertEquals(List.of("service-replies:read"),RbacPolicy.REQUIRES.get("service-replies:write"));
    }
    @Test void requiresLoginHeadquartersAndSeparateReadWritePrivileges()throws Exception{
        json(get(BASE),null,null,401);json(get(BASE),branch,null,403);d.update("INSERT INTO role_permission VALUES('manager','service-replies:read')");json(get(BASE),branch,null,403);
        d.update("DELETE FROM role_permission WHERE role_id='hq' AND permission_code='service-replies:write'");json(get(BASE),hq,null,200);save(config(),0,403);
        json(post(BASE+"/preview"),hq,Map.of("type","TEXT","text","你好","eventKey",""),200);
        assertThrows(org.springframework.web.server.ResponseStatusException.class,()->RbacPolicy.normalize(d,List.of("service-replies:write"),"STORE"));
    }
    @Test void versionedSaveIsImmediateAtomicAndAuditedWithoutReplyBodies()throws Exception{
        var settings=config();settings.put("welcome",Map.of("enabled",true,"content","新欢迎文案"));assertEquals(1,integer(save(settings,0,200),"revision",0));
        save(config(),0,409);assertTrue(callback(xml("event","","subscribe","","s1"),false).contains("新欢迎文案"));
        assertTrue(d.count("SELECT COUNT(*) FROM audit_log WHERE action='service-replies.save'")>0);assertFalse(d.stringify(d.rows("SELECT detail FROM audit_log WHERE action='service-replies.save'")).contains("新欢迎文案"));
    }
    @Test void keywordOrderExactContainsAndUnicodeMatching()throws Exception{
        var settings=config();settings.put("rules",List.of(rule("a","KEYWORD","EXACT","Hello","英文精确"),rule("b","KEYWORD","CONTAINS","预约","预约介绍"),rule("c","KEYWORD","EXACT","预约","后面的规则")));save(settings,0,200);
        assertTrue(callback(xml("text"," ＨＥＬＬＯ ","","","k1"),false).contains("英文精确"));assertTrue(callback(xml("text","我要预约一下","","","k2"),false).contains("预约介绍"));assertTrue(callback(xml("text","预约","","","k3"),false).contains("预约介绍"));
        assertTrue(callback(xml("text","hello world","","","k4"),false).contains("收到您的消息"));
    }
    @Test void foreignBookingDraftsUseExistingContractAndOnlyApplyAfterExplicitSave()throws Exception{
        var settings=config();settings.put("balance",Map.of("mode","CONTACT","content","原有余额回复"));
        var english=rule("booking-en-pending-v1","KEYWORD","CONTAINS","booking","Online booking is not available yet. Please contact your preferred store directly. A message does not confirm, change or cancel a booking.");
        english.put("keywords",List.of("booking","reservation","appointment","reschedule","rebook","book a","book an","book for","book with","to book","can i book","cancel my","cancel the","available time","available slot"));
        var japanese=rule("booking-ja-pending-v1","KEYWORD","CONTAINS","予約","オンライン予約は現在ご利用いただけません。予約・日時変更・キャンセルは店舗へ直接ご連絡ください。店舗からの確認をお待ちください。");
        japanese.put("keywords",List.of("予約","よやく","ヨヤク","キャンセル","日時変更","空き状況","空き時間","空いていますか","空いてますか"));
        settings.put("rules",List.of(rule("cn","KEYWORD","CONTAINS","预约","原有中文预约回复"),rule("history","KEYWORD","CONTAINS","消费记录","原有消费记录回复"),english,japanese));
        var preview=json(post(BASE+"/preview"),hq,Map.of("config",settings,"type","TEXT","text","I would like a BOOKING","eventKey",""),200);
        assertEquals(english.get("content"),preview.get("content"));assertEquals(0,integer(json(get(BASE),hq,null,200),"revision",-1));
        assertEquals(0,d.count("SELECT COUNT(*) FROM wechat_service_reply_event"));
        assertEquals("收到您的消息，我们会尽快回复。",messages.codec.parse(callback(xml("text","I would like a BOOKING","","","before-save"),false)).get("Content"));
        int appointments=d.count("SELECT COUNT(*) FROM appointment");save(settings,0,200);
        for(String text:List.of("I would like a BOOKING","Can I reschedule my appointment?"," ＢＯＯＫＩＮＧ ","Could I book a visit?","Cancel my reservation")){
            assertEquals(english.get("content"),messages.codec.parse(callback(xml("text",text,"","",id()),false)).get("Content"));
        }
        for(String text:List.of("予約を変更したいです","キャンセルしたいです","空いていますか","ﾖﾔｸ")){
            assertEquals(japanese.get("content"),messages.codec.parse(callback(xml("text",text,"","",id()),true)).get("Content"));
        }
        assertEquals("原有中文预约回复",messages.codec.parse(callback(xml("text","我想预约","","",id()),false)).get("Content"));
        assertEquals("原有消费记录回复",messages.codec.parse(callback(xml("text","查一下消费记录","","",id()),false)).get("Content"));
        assertEquals("原有余额回复",messages.codec.parse(callback(xml("text","BALANCE","","",id()),true)).get("Content"));
        for(String text:List.of("Facebook","notebook","Hello"))assertEquals("收到您的消息，我们会尽快回复。",messages.codec.parse(callback(xml("text",text,"","",id()),false)).get("Content"));
        assertEquals(appointments,d.count("SELECT COUNT(*) FROM appointment"));
        settings.put("enabled",false);save(settings,1,200);assertEquals("success",callback(xml("text","booking","","",id()),false));
        assertEquals("原有余额回复",messages.codec.parse(callback(xml("text","balance","","",id()),false)).get("Content"));
    }
    @Test void masterWelcomeRuleAndFallbackSwitchesCanEachSuppressReplies()throws Exception{
        var settings=config();settings.put("enabled",false);save(settings,0,200);assertEquals("success",callback(xml("text","你好","","","off1"),false));assertEquals("success",callback(xml("event","","subscribe","","off2"),false));
        settings.put("enabled",true);settings.put("welcome",Map.of("enabled",false,"content","欢迎"));settings.put("fallback",Map.of("enabled",false,"content",""));var disabled=rule("a","KEYWORD","EXACT","你好","问好");disabled.put("enabled",false);settings.put("rules",List.of(disabled));save(settings,1,200);
        assertEquals("success",callback(xml("text","你好","","","off3"),false));assertEquals("success",callback(xml("event","","subscribe","","off4"),false));
    }
    @Test void builtinBalanceAndBindingRemainHigherPriorityThanBroadMatchingAndMasterSwitch()throws Exception{
        var settings=config();settings.put("rules",List.of(rule("broad","KEYWORD","CONTAINS","余","不能覆盖会员指令")));save(settings,0,200);
        String result=callback(xml("text","余额","","","balance1"),false);assertTrue(result.contains("绑定"));assertFalse(result.contains("不能覆盖"));assertFalse(result.contains("¥"));
        settings.put("enabled",false);save(settings,1,200);assertTrue(callback(xml("text","绑定错误","","","balance2"),false).contains("格式不正确"));assertTrue(callback(xml("event","","CLICK","MEMBER_BALANCE","balance3"),false).contains("绑定"));
    }
    @Test void menuKeysAreExactAndUnsubscribeOrDeliveryEventsNeverTriggerFallback()throws Exception{
        var settings=config();settings.put("rules",List.of(rule("menu","MENU","EXACT","CONTACT","欢迎联系我们")));save(settings,0,200);
        assertTrue(callback(xml("event","","CLICK","CONTACT","menu1"),false).contains("欢迎联系我们"));assertEquals("success",callback(xml("event","","CLICK","contact","menu2"),false));
        assertEquals("success",callback(xml("event","","unsubscribe","","menu3"),false));assertEquals("success",callback(xml("event","","TEMPLATESENDJOBFINISH","","menu4"),false));assertEquals("success",callback(xml("image","你好","","","image1"),false));
    }
    @Test void wechatRetryReturnsOriginalAnswerAndOnlyOnePrivacyLimitedEvent()throws Exception{
        String original=xml("text","客户私人咨询内容","","","retry1"),answer=callback(original,false);var settings=config();settings.put("fallback",Map.of("enabled",true,"content","改过的回复"));save(settings,0,200);
        assertEquals(answer,callback(original,false));assertEquals(1,d.count("SELECT COUNT(*) FROM wechat_service_reply_event"));String recent=d.stringify(json(get(BASE),hq,null,200).get("recent"));assertFalse(recent.contains("oa_customer"));assertFalse(recent.contains("客户私人"));assertFalse(recent.contains("收到您的消息"));
    }
    @Test void encryptedReplyEscapesXmlAndRejectsForgedCallbacks()throws Exception{
        var settings=config();settings.put("fallback",Map.of("enabled",true,"content","您好 <客户> & ]]>\n下一行"));save(settings,0,200);
        String result=callback(xml("text","你好","","","safe1"),true);assertEquals("您好 <客户> & ]]>\n下一行",messages.codec.parse(result).get("Content"));
        var response=mvc.perform(post("/api/wechat/service/messages").queryParam("timestamp",Long.toString(Instant.now().getEpochSecond())).queryParam("nonce","forged").queryParam("signature","bad").contentType("application/xml").content(xml("text","余额","","","bad"))).andReturn().getResponse();assertEquals(403,response.getStatus());assertEquals(1,d.count("SELECT COUNT(*) FROM wechat_service_reply_event"));
    }
    @Test void previewUsesUnsavedSettingsWithoutSavingSendingOrReadingCustomerBalances()throws Exception{
        var settings=config();settings.put("rules",List.of(rule("preview","KEYWORD","EXACT","营业时间","10点开始")));
        var result=json(post(BASE+"/preview"),hq,Map.of("config",settings,"type","TEXT","text","营业时间","eventKey",""),200);assertEquals("10点开始",result.get("content"));assertTrue(bool(result,"simulated"));assertEquals(0,integer(json(get(BASE),hq,null,200),"revision",-1));assertEquals(0,d.count("SELECT COUNT(*) FROM wechat_service_reply_event"));
        assertTrue(bool(json(post(BASE+"/preview"),hq,Map.of("type","TEXT","text","余额","eventKey",""),200),"systemCommand"));
    }
    @Test void legacyConfigurationDefaultsToQueryAndOlderWritersPreserveTheChosenBalancePolicy()throws Exception{
        var legacy=json(get(BASE),hq,null,200);assertEquals("QUERY",d.object(d.object(legacy.get("config")).get("balance")).get("mode"));
        var settings=config();settings.put("balance",Map.of("mode","CONTACT","content","余额请咨询门店。"));save(settings,0,200);
        var oldClient=config();oldClient.put("welcome",Map.of("enabled",true,"content","旧版页面修改欢迎语"));var saved=save(oldClient,1,200);
        assertEquals("CONTACT",d.object(d.object(saved.get("config")).get("balance")).get("mode"));
        assertEquals("余额请咨询门店。",messages.codec.parse(callback(xml("text","余额","","","old-client"),false)).get("Content"));
        var preview=json(post(BASE+"/preview"),hq,Map.of("config",oldClient,"type","TEXT","text","余额","eventKey",""),200);assertEquals("余额请咨询门店。",preview.get("content"));
    }
    @Test void contactBalanceWorksForTextMenuAndPreviewIndependentlyOfTheOrdinaryReplySwitch()throws Exception{
        var settings=config();settings.put("enabled",false);settings.put("balance",Map.of("mode","CONTACT","content","您好，余额请咨询门店。"));save(settings,0,200);
        for(String word:List.of("余额","查余额","会员余额"," ＢＡＬＡＮＣＥ "))assertEquals("您好，余额请咨询门店。",messages.codec.parse(callback(xml("text",word,"","",id()),false)).get("Content"));
        assertEquals("您好，余额请咨询门店。",messages.codec.parse(callback(xml("event","","CLICK","MEMBER_BALANCE","contact-menu"),true)).get("Content"));
        var preview=json(post(BASE+"/preview"),hq,Map.of("type","TEXT","text","余额","eventKey",""),200);assertEquals("您好，余额请咨询门店。",preview.get("content"));assertFalse(bool(preview,"systemCommand"));
        assertEquals("success",callback(xml("text","普通问题","","","contact-off"),false));
        assertEquals(5,d.count("SELECT COUNT(*) FROM wechat_service_reply_event WHERE rule_name='会员余额咨询门店' AND replied=TRUE"));
    }
    @Test void contactPolicyKeepsBindingControlsKeywordRulesAndOriginalRetryReplies()throws Exception{
        var settings=config();settings.put("balance",Map.of("mode","CONTACT","content","会员余额请咨询门店。"));settings.put("rules",List.of(rule("history","KEYWORD","CONTAINS","消费记录","消费记录请咨询门店。"),rule("booking","KEYWORD","CONTAINS","预约","预约功能正在开发中。")));save(settings,0,200);
        assertTrue(callback(xml("text","查一下消费记录","","","history-contact"),false).contains("消费记录请咨询门店。"));assertTrue(callback(xml("text","我想预约","","","booking-contact"),false).contains("预约功能正在开发中。"));
        assertTrue(callback(xml("text","绑定错误","","","contact-bind"),false).contains("格式不正确"));assertTrue(callback(xml("text","解绑","","","contact-unbind"),false).contains("已解绑"));
        String original=xml("text","余额","","","policy-retry"),answer=callback(original,false);
        settings.put("balance",Map.of("mode","QUERY","content","会员余额请咨询门店。"));save(settings,1,200);
        assertEquals(answer,callback(original,false));assertTrue(callback(xml("text","余额","","","policy-new"),false).contains("绑定"));
    }
    @Test void invalidBalanceModeAndBlankOrOversizedConsultationCannotBeSaved()throws Exception{
        for(var balance:List.of(Map.of("mode","UNKNOWN","content","请咨询门店"),Map.of("mode","CONTACT","content"," "),Map.of("mode","CONTACT","content","汉".repeat(667)))){
            var settings=config();settings.put("balance",balance);save(settings,0,400);
        }
        assertEquals(0,integer(json(get(BASE),hq,null,200),"revision",-1));
        assertEquals("QUERY",d.object(replies.config().get("balance")).get("mode"));
    }
    @Test void invalidRulesAndOversizedRepliesCannotPartiallySave()throws Exception{
        for(Map<String,Object> bad:List.of(rule("bad","KEYWORD","EXACT","余额","覆盖"),rule("bad","MENU","EXACT","MEMBER_BALANCE","覆盖"),rule("bad","KEYWORD","REGEX",".*","错误"),rule("bad","KEYWORD","EXACT","你好","汉".repeat(667)),rule("bad","KEYWORD","EXACT","你好",""),rule("bad","KEYWORD","EXACT","你好","\u0000"))){var settings=config();settings.put("rules",List.of(bad));save(settings,0,400);}
        var duplicate=config();duplicate.put("rules",List.of(rule("dup","KEYWORD","EXACT","一","答"),rule("dup","KEYWORD","EXACT","二","答")));save(duplicate,0,400);assertEquals(0,integer(json(get(BASE),hq,null,200),"revision",-1));
    }
    @Test void retentionCleansOldMetadataAndExpiredRetryCannotDuplicateLog()throws Exception{
        d.update("INSERT INTO wechat_service_reply_event VALUES('old','TEXT','旧规则',TRUE,'2000-01-01T00:00:00+08:00')");String original=xml("text","测试","","","late");callback(original,false);assertEquals(1,d.count("SELECT COUNT(*) FROM wechat_service_reply_event"));d.update("DELETE FROM member_service_receipt");callback(original,false);assertEquals(1,d.count("SELECT COUNT(*) FROM wechat_service_reply_event"));
    }
}
