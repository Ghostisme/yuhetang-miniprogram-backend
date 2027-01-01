package com.yuwatang.reservation;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import static com.yuwatang.reservation.Data.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

@SpringBootTest(properties={
    "spring.datasource.url=jdbc:h2:mem:yht_chat_transfer;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=15000",
    "spring.datasource.username=sa","spring.datasource.password=","app.mode=local","app.data-dir=target/isolated-chat-transfer",
    "app.jwt-secret=isolated-chat-transfer-tests-secret-more-than-32-characters","app.admin-password=Yht@9800dev","app.pms.enabled=false",
    "app.wechat.app-id=","app.wechat.secret=","app.wechat.service-app-id=","app.wechat.service-secret=",
    "app.wechat.customer-template=","app.wechat.service-template="
})
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ChatTransferIntegrationTest {
    @Autowired MockMvc mvc;@Autowired Data d;@Autowired AuthService auth;@Autowired ChatService chat;
    @Autowired CustomerProfiles profiles;@Autowired Bootstrap bootstrap;@Autowired WebSecurity security;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactionManager;
    @Autowired ChatTransfers transfers;
    @MockitoBean WechatGateway wx;
    String hq,agent,peer,destination,customer,customerToken,openid;
    @BeforeAll void users(){
        bootstrap.user("transfer-agent","transfer-agent","常德客服甲","changde","frontdesk","unused-fixture-password");
        bootstrap.user("transfer-peer","transfer-peer","常德客服乙","changde","frontdesk","unused-fixture-password");
        d.update("INSERT INTO app_role VALUES('routing-only','客服分配配置员','GLOBAL',FALSE)");
        d.update("INSERT INTO role_permission VALUES('routing-only','chat:routing-config')");
        bootstrap.user("routing-configurer","routing-configurer","分配配置员",null,"routing-only","unused-fixture-password");
    }
    @BeforeEach void reset(){
        for(String table:List.of("chat_route","chat_message","chat_receipt","chat_entry","chat_entry_binding","chat_transfer","chat_transfer_grant","chat_conversation"))d.update("DELETE FROM "+table);
        d.update("DELETE FROM app_setting WHERE setting_key='customerChatDefaultStoreId'");d.update("INSERT INTO app_setting VALUES('customerChatDefaultStoreId','changde')");
        d.update("UPDATE app_user SET enabled=TRUE,store_id='changde' WHERE id IN ('transfer-agent','transfer-peer')");
        d.update("UPDATE store SET enabled=TRUE");security.limits.clear();
        hq=token("hq");agent=token("transfer-agent");peer=token("transfer-peer");destination=token("yuyao-manager");
        openid="transfer-"+id();customerToken=str(auth.customerSession(openid,true),"token");customer=str(d.one("SELECT id FROM customer_identity WHERE openid=?",openid),"id");
        String code=id();when(wx.phoneNumber(code)).thenReturn("13900008101");profiles.phone(customer,Map.of("name","转接测试客户","code",code,"consent",true));
        clearInvocations(wx);when(wx.sendCustomerText(anyString(),anyString())).thenReturn(Map.of("errcode",0));
    }
    String token(String user){return auth.token(user,"ADMIN",integer(d.one("SELECT token_version FROM app_user WHERE id=?",user),"tokenVersion",0));}
    ResultActions call(MockHttpServletRequestBuilder req,String token,Object body)throws Exception{
        if(token!=null)req.header("Authorization","Bearer "+token);if(body!=null)req.contentType("application/json").content(d.stringify(body));return mvc.perform(req);
    }
    String body(ResultActions result,int status)throws Exception{var r=result.andReturn().getResponse();String text=r.getContentAsString(StandardCharsets.UTF_8);assertEquals(status,r.getStatus(),text);return text;}
    Map<String,Object> json(ResultActions result,int status)throws Exception{return d.object(body(result,status));}
    @SuppressWarnings("unchecked") List<Map<String,Object>> items(Map<String,Object> result){return (List<Map<String,Object>>)result.get("items");}
    void grant(String user)throws Exception{json(call(put("/api/admin/chat-routing/operators/"+user),hq,Map.of("enabled",true,"storeId","changde")),200);}
    String open(String store)throws Exception{return str(json(call(post("/api/me/chats"),customerToken,Map.of("storeId",store)),200),"id");}
    Map<String,Object> c(String cid){return d.one("SELECT * FROM chat_conversation WHERE id=?",cid);}
    Map<String,Object> input(String target,int version){return new LinkedHashMap<>(Map.of("storeId",target,"reason","请协助确认到店安排","requestId",id(),"expectedVersion",version));}
    Map<String,Object> transfer(String cid,String who,String target,int version)throws Exception{return json(call(post("/api/admin/chats/"+cid+"/transfer"),who,input(target,version)),200);}
    Map<String,Object> send(String cid,String text)throws Exception{return json(call(post("/api/me/chats/"+cid+"/messages"),customerToken,Map.of("content",text,"clientKey",id())),200);}
    void accept(String cid,String who)throws Exception{json(call(post("/api/admin/chats/"+cid+"/accept"),who,null),200);}
    Map<String,Object> event(String entry){return new LinkedHashMap<>(Map.of("FromUserName",openid,"MsgType","event","Event","user_enter_tempsession","SessionFrom",entry,"CreateTime",Instant.now().getEpochSecond()));}
    String nativeOpen(String store){var e=chat.entry(customer,store);assertEquals("ENTRY",chat.receive(event(str(e,"sessionFrom"))));return str(d.one("SELECT conversation_id FROM chat_route WHERE openid=?",openid),"conversationId");}
    void nativeText(String text){assertEquals("STORED",chat.receive(Map.of("FromUserName",openid,"MsgType","text","Content",text,"CreateTime",Instant.now().getEpochSecond(),"MsgId",id())));}

    @Test void configurationIsInRoutingModuleAndDoesNotGrantEveryFrontdeskAccount()throws Exception{
        String cid=open("");body(call(post("/api/admin/chats/"+cid+"/transfer"),agent,input("yuyao",0)),403);
        body(call(get("/api/admin/chat-routing/operators"),agent,null),403);
        var initial=json(call(get("/api/admin/chat-routing/operators?storeId=changde"),hq,null),200);
        assertTrue(items(initial).stream().noneMatch(u->bool(u,"canTransfer")));
        // A routing administrator need not receive broad user/role-editing permission.
        json(call(put("/api/admin/chat-routing/operators/transfer-agent"),token("routing-configurer"),Map.of("enabled",true,"storeId","changde")),200);
        assertTrue(d.strings(json(call(get("/api/admin/me"),agent,null),200).get("permissions")).contains("chat:transfer"));
        assertFalse(d.strings(json(call(get("/api/admin/me"),peer,null),200).get("permissions")).contains("chat:transfer"));
        assertEquals(0,d.count("SELECT COUNT(*) FROM role_permission WHERE role_id='frontdesk' AND permission_code='chat:transfer'"));
        body(call(put("/api/admin/chat-routing/operators/transfer-peer"),agent,Map.of("enabled",true,"storeId","changde")),403);
        body(call(put("/api/admin/chat-routing"),agent,Map.of("storeId","yuyao")),403);
        json(call(put("/api/admin/chat-routing/operators/transfer-agent"),hq,Map.of("enabled",false,"storeId","changde")),200);
        body(call(post("/api/admin/chats/"+cid+"/transfer"),agent,input("yuyao",0)),403);
    }

    @Test void grantsDoNotFollowAnAccountMovedToAnotherStoreAndCanBeRevokedWhileDisabled()throws Exception{
        grant("transfer-agent");d.update("UPDATE app_user SET store_id='yuyao' WHERE id='transfer-agent'");
        assertFalse(d.strings(json(call(get("/api/admin/me"),agent,null),200).get("permissions")).contains("chat:transfer"));
        body(call(put("/api/admin/chat-routing/operators/transfer-agent"),hq,Map.of("enabled",true,"storeId","changde")),409);
        d.update("UPDATE app_user SET store_id='changde',enabled=FALSE WHERE id='transfer-agent'");
        body(call(put("/api/admin/chat-routing/operators/transfer-agent"),hq,Map.of("enabled",true,"storeId","changde")),400);
        json(call(put("/api/admin/chat-routing/operators/transfer-agent"),hq,Map.of("enabled",false,"storeId","changde")),200);
        assertEquals(0,d.count("SELECT COUNT(*) FROM chat_transfer_grant"));
    }

    @Test void changingStoreThroughAccountManagementPermanentlyRemovesTheOldGrant()throws Exception{
        grant("transfer-agent");
        var account=new LinkedHashMap<String,Object>(Map.of("id","transfer-agent","username","transfer-agent","displayName","常德客服甲","storeId","yuyao","roleIds",List.of("frontdesk"),"enabled",true,"password",""));
        json(call(put("/api/admin/users"),hq,account),200);assertEquals(0,d.count("SELECT COUNT(*) FROM chat_transfer_grant WHERE user_id='transfer-agent'"));
        account.put("storeId","changde");json(call(put("/api/admin/users"),hq,account),200);
        assertFalse(d.strings(json(call(get("/api/admin/me"),token("transfer-agent"),null),200).get("permissions")).contains("chat:transfer"));
    }

    @Test void transferPreservesThreadAndHistoryAndWakesTargetAfterSourceReadEverything()throws Exception{
        grant("transfer-agent");String cid=open("");var original=send(cid,"客户原始问题");long last=((Number)original.get("seq")).longValue();
        json(call(patch("/api/admin/chats/"+cid+"/read"),agent,Map.of("throughSeq",last)),200);
        assertEquals(0,integer(json(call(get("/api/admin/chats/unread"),agent,null),200),"unreadTotal",-1));
        int profileCount=d.count("SELECT COUNT(*) FROM store_customer");var receipt=transfer(cid,agent,"yuyao",0);
        assertEquals("changde",receipt.get("fromStoreId"));assertEquals("yuyao",c(cid).get("storeId"));assertEquals("OPEN",c(cid).get("status"));assertEquals("",str(c(cid),"assignedAdminId"));
        assertEquals(profileCount,d.count("SELECT COUNT(*) FROM store_customer"));assertEquals(1,d.count("SELECT COUNT(*) FROM chat_conversation"));
        var unread=json(call(get("/api/admin/chats/unread"),destination,null),200);assertEquals(1,integer(unread,"unreadTotal",0));assertTrue(((Number)unread.get("latestSeq")).longValue()>last);
        var target=json(call(get("/api/admin/chats/"+cid+"/messages"),destination,null),200);assertEquals(2,items(target).size());assertEquals("SYSTEM",items(target).get(1).get("direction"));
        var visible=json(call(get("/api/me/chats/"+cid+"/messages"),customerToken,null),200);assertEquals(1,items(visible).size());assertEquals(original.get("id"),items(visible).get(0).get("id"));
        assertFalse(d.stringify(visible).contains("请协助确认到店安排"));assertFalse(d.stringify(visible).contains("entryStoreId"));
        for(String action:List.of("messages","transfer-targets"))body(call(get("/api/admin/chats/"+cid+"/"+action),agent,null),404);
        body(call(patch("/api/admin/chats/"+cid+"/read"),agent,Map.of("throughSeq",Long.MAX_VALUE)),404);
        body(call(post("/api/admin/chats/"+cid+"/messages"),agent,Map.of("content","旧客服不能回复","clientKey",id())),404);
        assertEquals(1,integer(json(call(get("/api/admin/chat-transfers"),agent,null),200),"total",0));
        assertEquals(0,integer(json(call(get("/api/admin/chat-transfers"),token("bai-manager"),null),200),"total",-1));
        body(call(get("/api/admin/chat-transfers?storeId=yuyao"),agent,null),404);verify(wx,never()).sendCustomerText(anyString(),anyString());
    }

    @Test void onlyAssignedAgentOrHeadquartersSupervisorCanTransferActiveThread()throws Exception{
        grant("transfer-agent");grant("transfer-peer");String cid=open("");accept(cid,agent);
        body(call(post("/api/admin/chats/"+cid+"/transfer"),peer,input("yuyao",0)),409);
        transfer(cid,agent,"yuyao",0);
        body(call(post("/api/admin/chats/"+cid+"/messages"),destination,Map.of("content","先接入","clientKey",id())),409);
        accept(cid,destination);json(call(post("/api/admin/chats/"+cid+"/messages"),destination,Map.of("content","已由余姚接待","clientKey",id())),200);
        transfer(cid,hq,"bai-le-men",1);assertEquals("OPEN",c(cid).get("status"));
    }

    @Test void targetCatalogContainsOnlyEnabledStoreIdsAndNamesWithoutBroadeningDataScope()throws Exception{
        grant("transfer-agent");String cid=open("");d.update("UPDATE store SET enabled=FALSE WHERE id='huashan'");
        String text=body(call(get("/api/admin/chats/"+cid+"/transfer-targets"),agent,null),200);
        List<Map<String,Object>> targets=d.json.readValue(text,new com.fasterxml.jackson.core.type.TypeReference<>(){});
        assertTrue(targets.stream().allMatch(s->s.keySet().equals(Set.of("id","name"))));
        assertTrue(targets.stream().noneMatch(s->Set.of("changde","huashan").contains(str(s,"id"))));
        assertEquals(1,d.json.readTree(body(call(get("/api/admin/stores"),agent,null),200)).size());
        String foreign=open("yuyao");body(call(get("/api/admin/chats/"+foreign+"/transfer-targets"),agent,null),404);
    }

    @Test void validationAndExistingTargetThreadRejectAtomically()throws Exception{
        grant("transfer-agent");String cid=open("");String conflict=open("yuyao");
        body(call(post("/api/admin/chats/"+cid+"/transfer"),agent,input("yuyao",0)),409);
        body(call(post("/api/admin/chats/"+cid+"/transfer"),agent,input("changde",0)),400);
        d.update("UPDATE store SET enabled=FALSE WHERE id='huashan'");body(call(post("/api/admin/chats/"+cid+"/transfer"),agent,input("huashan",0)),400);
        var invalid=input("bai-le-men",0);invalid.put("reason","长".repeat(501));body(call(post("/api/admin/chats/"+cid+"/transfer"),agent,invalid),400);
        body(call(post("/api/admin/chats/"+cid+"/transfer"),agent,input("bai-le-men",4)),409);
        invalid=input("bai-le-men",0);invalid.remove("expectedVersion");body(call(post("/api/admin/chats/"+cid+"/transfer"),agent,invalid),400);
        assertEquals(0,d.count("SELECT COUNT(*) FROM chat_transfer"));assertEquals(0,d.count("SELECT COUNT(*) FROM chat_message WHERE kind='transfer'"));assertEquals("changde",c(cid).get("storeId"));assertEquals("yuyao",c(conflict).get("storeId"));
        accept(cid,agent);json(call(post("/api/admin/chats/"+cid+"/end"),agent,null),200);body(call(post("/api/admin/chats/"+cid+"/transfer"),agent,input("bai-le-men",0)),409);
    }

    @Test void duplicateAndConcurrentRetriesCreateOneTransferAndOneUnreadSignal()throws Exception{
        grant("transfer-agent");String cid=open("");var in=input("yuyao",0);var ready=new CountDownLatch(2);var go=new CountDownLatch(1);var pool=Executors.newFixedThreadPool(2);
        try{
            List<Future<Map<String,Object>>> jobs=new ArrayList<>();for(int i=0;i<2;i++)jobs.add(pool.submit(()->{ready.countDown();go.await(5,TimeUnit.SECONDS);return json(call(post("/api/admin/chats/"+cid+"/transfer"),agent,in),200);}));
            assertTrue(ready.await(5,TimeUnit.SECONDS));go.countDown();assertEquals(jobs.get(0).get(15,TimeUnit.SECONDS).get("id"),jobs.get(1).get(15,TimeUnit.SECONDS).get("id"));
        }finally{pool.shutdownNow();}
        assertEquals(1,d.count("SELECT COUNT(*) FROM chat_transfer"));assertEquals(1,d.count("SELECT COUNT(*) FROM chat_message WHERE kind='transfer'"));
        var changed=new LinkedHashMap<>(in);changed.put("reason","不同原因");body(call(post("/api/admin/chats/"+cid+"/transfer"),agent,changed),409);
        assertFalse(body(call(post("/api/admin/chats/"+cid+"/transfer"),agent,in),200).contains("openid"));
    }

    @Test void genericAndExplicitWebEntriesStayOnTheTransferredThreadThenNewConsultUsesCurrentDefault()throws Exception{
        grant("transfer-agent");String cid=open("");send(cid,"不要丢失历史");transfer(cid,agent,"yuyao",0);
        assertEquals(cid,open(""));assertEquals(cid,open("changde"));send(cid,"继续咨询");assertEquals("yuyao",c(cid).get("storeId"));
        assertNotEquals(cid,open("bai-le-men"));accept(cid,destination);json(call(post("/api/admin/chats/"+cid+"/end"),destination,null),200);
        json(call(put("/api/admin/chat-routing"),hq,Map.of("storeId","huashan")),200);
        String next=str(json(call(post("/api/me/chats/"+cid+"/restart"),customerToken,null),200),"id");assertNotEquals(cid,next);assertEquals("huashan",c(next).get("storeId"));assertEquals(next,open(""));
        assertEquals(2,chat.messages(cid,0,0).size());
    }

    @Test void explicitOriginAndMultiHopTransfersPreserveAliasesAndRejectStaleVersions()throws Exception{
        grant("transfer-agent");String cid=open("changde");transfer(cid,agent,"yuyao",0);transfer(cid,hq,"bai-le-men",1);transfer(cid,hq,"changde",2);
        assertEquals(cid,open("changde"));assertEquals(cid,open("yuyao"));body(call(post("/api/admin/chats/"+cid+"/transfer"),agent,input("huashan",0)),409);
        accept(cid,agent);json(call(post("/api/admin/chats/"+cid+"/end"),agent,null),200);json(call(put("/api/admin/chat-routing"),hq,Map.of("storeId","huashan")),200);
        String next=str(json(call(post("/api/me/chats/"+cid+"/restart"),customerToken,null),200),"id");assertEquals("changde",c(next).get("storeId"));
    }

    @Test void nativeEntryAndInboundMessagesStayAtDestinationWithoutResettingWechatQuota()throws Exception{
        grant("transfer-agent");String cid=nativeOpen("");nativeText("原生微信咨询");var before=c(cid);transfer(cid,agent,"yuyao",0);
        assertEquals(before.get("replyDeadline"),c(cid).get("replyDeadline"));assertEquals(before.get("replyRemaining"),c(cid).get("replyRemaining"));
        assertEquals(cid,nativeOpen(""));assertEquals("ENTRY",chat.receive(event("yht-store:changde")));assertEquals(cid,str(d.one("SELECT conversation_id FROM chat_route WHERE openid=?",openid),"conversationId"));
        nativeText("转接后继续发消息");assertEquals("yuyao",c(cid).get("storeId"));assertEquals(1,d.count("SELECT COUNT(*) FROM chat_conversation"));assertEquals(2,chat.messages(cid,0,0).size());
        accept(cid,destination);json(call(post("/api/admin/chats/"+cid+"/end"),destination,null),200);assertEquals("ENDED_ENTRY",chat.receive(event(str(chat.entry(customer,""),"sessionFrom"))));
        json(call(put("/api/admin/chat-routing"),hq,Map.of("storeId","huashan")),200);nativeText("新的咨询");
        String next=str(d.one("SELECT conversation_id FROM chat_route WHERE openid=?",openid),"conversationId");assertNotEquals(cid,next);assertEquals("huashan",c(next).get("storeId"));verify(wx,never()).sendCustomerText(anyString(),anyString());
    }

    @Test void nativeInactiveRouteAndSendingReplyCannotBeTransferred()throws Exception{
        grant("transfer-agent");String cid=nativeOpen("");nativeText("问题");nativeOpen("bai-le-men");body(call(post("/api/admin/chats/"+cid+"/transfer"),agent,input("yuyao",0)),409);
        nativeOpen("");accept(cid,agent);
        String mid=id();d.update("INSERT INTO chat_message(id,conversation_id,direction,kind,content,delivery_status,sender_name,created_at) VALUES(?,?,'OUT','text','发送中','SENDING','客服',?)",mid,cid,now());
        body(call(post("/api/admin/chats/"+cid+"/transfer"),agent,input("yuyao",0)),409);assertEquals("changde",c(cid).get("storeId"));assertEquals(0,d.count("SELECT COUNT(*) FROM chat_transfer"));
    }

    @Test void storeScopedRoleMayExplicitlyGrantTransferButNotHeadquartersRouting()throws Exception{
        assertTrue(RbacPolicy.normalize(d,List.of("chat:transfer"),"STORE").containsAll(Set.of("chat:read","chat:reply","chat:transfer")));
        for(String p:List.of("chat:route","chat:routing-config"))assertThrows(org.springframework.web.server.ResponseStatusException.class,()->RbacPolicy.normalize(d,List.of(p),"STORE"));
    }

    @Test void concurrentReceptionAndTransferHaveOneWinnerWithoutForeignAssignment()throws Exception{
        grant("transfer-peer");String cid=open("");var ready=new CountDownLatch(2);var go=new CountDownLatch(1);var pool=Executors.newFixedThreadPool(2);
        try{
            var accepting=pool.submit(()->{ready.countDown();go.await(5,TimeUnit.SECONDS);return call(post("/api/admin/chats/"+cid+"/accept"),agent,null).andReturn().getResponse().getStatus();});
            var moving=pool.submit(()->{ready.countDown();go.await(5,TimeUnit.SECONDS);return call(post("/api/admin/chats/"+cid+"/transfer"),peer,input("yuyao",0)).andReturn().getResponse().getStatus();});
            assertTrue(ready.await(5,TimeUnit.SECONDS));go.countDown();int accepted=accepting.get(15,TimeUnit.SECONDS),moved=moving.get(15,TimeUnit.SECONDS);
            if(moved==200){assertEquals(404,accepted);assertEquals("yuyao",c(cid).get("storeId"));assertEquals("OPEN",c(cid).get("status"));assertEquals("",str(c(cid),"assignedAdminId"));}
            else{assertEquals(200,accepted);assertEquals(409,moved);assertEquals("changde",c(cid).get("storeId"));assertEquals("transfer-agent",c(cid).get("assignedAdminId"));}
        }finally{pool.shutdownNow();}
    }

    @Test void sourceReadWaitingForTransferCommitCannotMarkTheDestinationRead()throws Exception{
        String cid=open("");send(cid,"待转接客户消息");var changed=new CountDownLatch(1);var commit=new CountDownLatch(1);var begun=new CountDownLatch(2);var pool=Executors.newFixedThreadPool(3);
        var supervisor=new Admin("hq","总部管理员","",Set.of("hq"),Set.of("chat:transfer","chat:read","chat:reply","chat:route"),true);
        try{
            var moving=pool.submit(()->new org.springframework.transaction.support.TransactionTemplate(transactionManager).execute(t->{var receipt=transfers.transfer(supervisor,cid,input("yuyao",0));changed.countDown();try{assertTrue(commit.await(10,TimeUnit.SECONDS));}catch(InterruptedException e){throw new RuntimeException(e);}return receipt;}));
            assertTrue(changed.await(10,TimeUnit.SECONDS));
            var reading=pool.submit(()->{begun.countDown();return call(get("/api/admin/chats/"+cid+"/messages"),agent,null).andReturn().getResponse().getStatus();});
            var marking=pool.submit(()->{begun.countDown();return call(patch("/api/admin/chats/"+cid+"/read"),agent,Map.of("throughSeq",Long.MAX_VALUE)).andReturn().getResponse().getStatus();});
            assertTrue(begun.await(5,TimeUnit.SECONDS));commit.countDown();moving.get(15,TimeUnit.SECONDS);assertEquals(404,reading.get(15,TimeUnit.SECONDS));assertEquals(404,marking.get(15,TimeUnit.SECONDS));
            assertTrue(integer(json(call(get("/api/admin/chats/unread"),destination,null),200),"unreadTotal",0)>0);
        }finally{commit.countDown();pool.shutdownNow();}
    }
}
