package com.yuwatang.reservation;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import static com.yuwatang.reservation.Data.*;

@Service
class ChatService {
    private static final org.slf4j.Logger log=org.slf4j.LoggerFactory.getLogger(ChatService.class);
    final Data d;final CatalogService catalog;final WechatGateway wx;final TransactionTemplate tx;final ChatAttachments attachments;final ChatCustomers customers;
    ChatService(Data d,CatalogService c,WechatGateway w,PlatformTransactionManager tm,ChatAttachments attachments,ChatCustomers customers){this.d=d;catalog=c;wx=w;tx=new TransactionTemplate(tm);this.attachments=attachments;this.customers=customers;}
    void lock(){d.one("SELECT * FROM app_setting WHERE setting_key='chatLock' FOR UPDATE");}
    String openid(String customer){return str(d.one("SELECT openid FROM customer_identity WHERE id=?",customer),"openid");}
    void store(String store){if(!store.isBlank()&&!bool(catalog.store(store),"enabled"))throw error(400,"该门店暂不可咨询。");}
    String entryStore(String openid,String source,long current){
        // Compatibility with previous clients: store context never establishes identity.
        // receive() independently requires an authorized customer account for the OpenID.
        if(source.startsWith("yht-store:")){
            String store=source.substring("yht-store:".length());
            if(store.isEmpty()||store.length()<=64&&d.count("SELECT COUNT(*) FROM store WHERE id=? AND enabled=TRUE",store)==1)return store;
            return null;
        }
        // Keep supporting identity-bound opaque entries issued to earlier clients.
        var entries=d.rows("SELECT * FROM chat_entry WHERE token=? AND openid=? AND expires_at>?",source,openid,current);
        if(entries.isEmpty())return null;
        String store=str(entries.get(0),"storeId");
        return store.isEmpty()||d.count("SELECT COUNT(*) FROM store WHERE id=? AND enabled=TRUE",store)==1?store:null;
    }
    String defaultStoreId(){
        var setting=d.rows("SELECT setting_value FROM app_setting WHERE setting_key='customerChatDefaultStoreId'");
        if(setting.isEmpty())return "";
        String target=str(setting.get(0),"settingValue");
        return target.isBlank()||d.count("SELECT COUNT(*) FROM store WHERE id=? AND enabled=TRUE",target)==0?"":target;
    }
    String routeTarget(String requested){if(!requested.isBlank()){store(requested);return requested;}return defaultStoreId();}
    Map<String,Object> routedConversation(String openid,String channel,String target,Map<String,Object> previous){
        if(target.isBlank())return previous!=null?previous:conversation(openid,channel,"");
        if(previous!=null&&str(previous,"storeId").isBlank()){
            var existing=d.rows("SELECT * FROM chat_conversation WHERE openid=? AND channel=? AND store_id=?",openid,channel,target);
            if(!existing.isEmpty())return existing.get(0);
            if(d.update("UPDATE chat_conversation SET store_id=?,updated_at=? WHERE id=? AND store_id=''",target,now(),previous.get("id"))==1)return d.one("SELECT * FROM chat_conversation WHERE id=?",previous.get("id"));
        }
        return conversation(openid,channel,target);
    }
    void requireRoutingAdmin(Admin a){a.require("chat:routing-config");AdminService.hq(a);}
    Map<String,Object> routingConfig(Admin a){
        requireRoutingAdmin(a);var setting=d.rows("SELECT setting_value FROM app_setting WHERE setting_key='customerChatDefaultStoreId'");String target=setting.isEmpty()?"":str(setting.get(0),"settingValue");var store=target.isBlank()?List.<Map<String,Object>>of():d.rows("SELECT id,name,enabled FROM store WHERE id=?",target);
        return Map.of("defaultStoreId",target,"defaultStoreName",store.isEmpty()?"":str(store.get(0),"name"),"defaultStoreEnabled",!store.isEmpty()&&bool(store.get(0),"enabled"),"unassignedCount",d.count("SELECT COUNT(*) FROM chat_conversation WHERE store_id=''"));
    }
    @Transactional public Map<String,Object> saveRoutingConfig(Admin a,String target){
        requireRoutingAdmin(a);if(target.isBlank())throw error(400,"请选择总部客服默认接待门店。");var store=catalog.store(target);if(!bool(store,"enabled"))throw error(400,"默认接待门店必须处于启用状态。");
        lock();if(d.update("UPDATE app_setting SET setting_value=? WHERE setting_key='customerChatDefaultStoreId'",target)==0)d.update("INSERT INTO app_setting VALUES('customerChatDefaultStoreId',?)",target);
        d.audit(a,target,"chat.default-store.save",target,"更新总部客服默认接待门店");return routingConfig(a);
    }
    @Transactional public Map<String,Object> applyDefaultStore(Admin a){
        requireRoutingAdmin(a);lock();String target=defaultStoreId();if(target.isBlank())throw error(409,"请先配置一个启用中的总部客服默认接待门店。");
        var rows=d.rows("SELECT id,openid,channel FROM chat_conversation WHERE store_id='' ORDER BY updated_at,id FOR UPDATE");int moved=0,skipped=0;
        for(var row:rows){
            if(d.count("SELECT COUNT(*) FROM chat_conversation WHERE openid=? AND channel=? AND store_id=?",row.get("openid"),row.get("channel"),target)>0){skipped++;continue;}
            moved+=d.update("UPDATE chat_conversation SET store_id=?,updated_at=? WHERE id=? AND store_id=''",target,now(),row.get("id"));
        }
        d.audit(a,target,"chat.default-store.apply",target,"总部待分配会话转入默认门店：已分配="+moved+"，冲突保留="+skipped);
        return Map.of("defaultStoreId",target,"moved",moved,"skipped",skipped,"unassignedCount",d.count("SELECT COUNT(*) FROM chat_conversation WHERE store_id=''"));
    }
    @Transactional public Map<String,Object> entry(String customer,String store){customers.require(customer);routeTarget(store);String token="yht_"+id().replace("-","");d.update("DELETE FROM chat_entry WHERE expires_at<?",Instant.now().getEpochSecond());d.update("INSERT INTO chat_entry VALUES(?,?,?,?)",token,openid(customer),store,Instant.now().getEpochSecond()+86400);return Map.of("sessionFrom",token);}
    Map<String,Object> boundEntry(String openid,String channel,String entry){
        var rows=d.rows("SELECT c.* FROM chat_entry_binding b JOIN chat_conversation c ON c.id=b.conversation_id AND c.openid=b.openid AND c.channel=b.channel WHERE b.openid=? AND b.channel=? AND b.entry_store_id=?",openid,channel,entry);
        return rows.isEmpty()?null:rows.get(0);
    }
    // All alias writes are serialized by chatLock, like conversation creation/transfer.
    void bindEntry(Map<String,Object> c,String entry){
        if(d.update("UPDATE chat_entry_binding SET conversation_id=? WHERE openid=? AND channel=? AND entry_store_id=?",c.get("id"),c.get("openid"),c.get("channel"),entry)==0)
            d.update("INSERT INTO chat_entry_binding(openid,channel,entry_store_id,conversation_id) VALUES(?,?,?,?)",c.get("openid"),c.get("channel"),entry,c.get("id"));
    }
    void bindEntryIfAvailable(Map<String,Object> c,String entry){
        var old=boundEntry(str(c,"openid"),str(c,"channel"),entry);
        if(old==null||"RESOLVED".equals(old.get("status"))||Objects.equals(old.get("id"),c.get("id")))bindEntry(c,entry);
    }
    void rememberEntry(Map<String,Object> c,String entry){
        d.update("UPDATE chat_conversation SET entry_store_id=? WHERE id=? AND entry_store_id IS NULL",entry,c.get("id"));bindEntry(c,entry);
    }
    Map<String,Object> atEntry(String openid,String channel,String entry,Map<String,Object> previous){
        String target=routeTarget(entry);var c=boundEntry(openid,channel,entry);
        if(c!=null){
            // Still allow legacy HQ-only sessions to follow a newly configured default.
            if(str(c,"storeId").isBlank()&&!target.isBlank()&&integer(c,"routingVersion",0)==0)c=routedConversation(openid,channel,target,c);
            return c;
        }
        var existing=conversations(openid,channel,target);
        c=existing.isEmpty()?routedConversation(openid,channel,target,entry.isBlank()?previous:null):existing.get(0);
        rememberEntry(c,entry);return c;
    }
    List<Map<String,Object>> conversations(String openid,String channel,String store){return d.rows("SELECT * FROM chat_conversation WHERE openid=? AND channel=? AND store_id=? ORDER BY CASE WHEN status='RESOLVED' THEN 1 ELSE 0 END,created_at DESC,id DESC LIMIT 1",openid,channel,store);}
    Map<String,Object> conversation(String openid,String channel,String store){var list=conversations(openid,channel,store);if(!list.isEmpty()&&!"RESOLVED".equals(list.get(0).get("status")))return list.get(0);String cid=id();String name="访客";var accounts=d.rows("SELECT a.display_name FROM customer_account a JOIN customer_identity i ON i.id=a.identity_id WHERE i.openid=?",openid);if(!accounts.isEmpty()&&!str(accounts.get(0),"displayName").isBlank())name=str(accounts.get(0),"displayName");var bookings=d.rows("SELECT customer_name FROM appointment a JOIN customer_identity c ON c.id=a.customer_id WHERE c.openid=? ORDER BY a.created_at DESC LIMIT 1",openid);if(name.equals("访客")&&!bookings.isEmpty())name=str(bookings.get(0),"customerName");d.update("INSERT INTO chat_conversation(id,openid,channel,store_id,display_name,status,last_preview,created_at,updated_at) VALUES(?,?,?,?,?,'OPEN','',?,?)",cid,openid,channel,store,name,now(),now());return d.one("SELECT * FROM chat_conversation WHERE id=?",cid);}
    @Transactional public Map<String,Object> webOpen(String customer,String store){customers.require(customer);lock();String openid=openid(customer);var hq=store.isBlank()?d.rows("SELECT * FROM chat_conversation WHERE openid=? AND channel='WEB' AND store_id='' ORDER BY created_at DESC LIMIT 1",openid):List.<Map<String,Object>>of();return publicConversation(atEntry(openid,"WEB",store,hq.isEmpty()?null:hq.get(0)));}
    @Transactional public Map<String,Object> webRestart(String customer,String cid){lock();var c=owned(customer,cid);if(!"RESOLVED".equals(c.get("status")))throw error(409,"当前咨询尚未结束，请继续当前对话。");String entry=c.get("entryStoreId")==null?str(c,"storeId"):str(c,"entryStoreId");var next=conversation(openid(customer),"WEB",routeTarget(entry));d.update("DELETE FROM chat_entry_binding WHERE conversation_id=?",cid);rememberEntry(next,entry);return publicConversation(next);}
    Map<String,Object> owned(String customer,String id){var c=d.one("SELECT * FROM chat_conversation WHERE id=? AND channel='WEB' AND openid=?",id,openid(customer));customers.require(customer);return c;}
    Map<String,Object> scoped(Admin a,String id){var c=d.one("SELECT * FROM chat_conversation WHERE id=?",id);a.store(str(c,"storeId"));return c;}
    @Transactional public Map<String,Object> adminThread(Admin a,String cid,long after,long before){var c=locked(a,cid);return Map.of("conversation",adminConversation(a,c),"items",adminMessages(cid,after,before));}
    Map<String,Object> publicConversation(Map<String,Object> c){
        var out=new LinkedHashMap<>(c);out.remove("openid");out.remove("activeKey");out.remove("assignedAdminId");out.remove("entryStoreId");
        var stores=d.rows("SELECT name FROM store WHERE id=?",str(c,"storeId"));out.put("storeName",stores.isEmpty()?"总部客服":str(stores.get(0),"name"));
        boolean active=!"WECHAT".equals(c.get("channel"))||d.count("SELECT COUNT(*) FROM chat_route WHERE conversation_id=?",c.get("id"))>0;
        out.put("activeRoute",active);return out;
    }
    Map<String,Object> adminConversation(Admin a,Map<String,Object> c){
        var out=publicConversation(c);boolean permitted=a.permissions().contains("chat:reply"),mine=a.id().equals(str(c,"assignedAdminId"));
        var customer=customers.view(str(c,"openid"));out.put("customer",customer);boolean identified=bool(customer,"profileComplete");
        if(bool(customer,"profileComplete"))out.put("displayName",str(customer,"name"));
        boolean active="ACTIVE".equals(c.get("status")),waiting="OPEN".equals(c.get("status"));
        boolean route=bool(out,"activeRoute"),window=!"WECHAT".equals(c.get("channel"))||route&&((Number)c.get("replyDeadline")).longValue()>Instant.now().getEpochSecond()&&integer(c,"replyRemaining",0)>0;
        out.put("assignedAdminId",str(c,"assignedAdminId"));out.put("canAccept",permitted&&identified&&waiting&&route);
        out.put("canReply",permitted&&identified&&active&&mine&&window);out.put("canEnd",permitted&&active&&mine);
        out.put("canRelease",active&&(permitted&&mine||a.hq()&&a.permissions().contains("chat:route")));
        out.put("canTransfer",ChatTransfers.allowed(a,c,route));
        return out;
    }
    static final String MESSAGE_FIELDS="seq,id,direction,kind,content,media_id,attachment_json,delivery_status,error_message,sender_name,created_at";
    List<Map<String,Object>> messages(String cid,long after,long before){return messagePage(cid,after,before,false);}
    List<Map<String,Object>> adminMessages(String cid,long after,long before){return messagePage(cid,after,before,true);}
    private List<Map<String,Object>> messagePage(String cid,long after,long before,boolean internal){return d.rows("SELECT "+MESSAGE_FIELDS+" FROM chat_message WHERE conversation_id=? AND seq>? AND seq<?"+(internal?"":" AND direction<>'SYSTEM'")+" ORDER BY seq "+(after>0?"ASC":"DESC")+" LIMIT 100",cid,Math.max(0,after),before<=0?Long.MAX_VALUE:before).stream().sorted(Comparator.comparingLong(m->((Number)m.get("seq")).longValue())).map(attachments::view).toList();}
    String message(String cid,String direction,String kind,String content,String media,String delivery,String sender,String key){String mid=id();d.update("INSERT INTO chat_message(id,conversation_id,direction,kind,content,media_id,delivery_status,sender_name,client_key,created_at) VALUES(?,?,?,?,?,?,?,?,?,?)",mid,cid,direction,kind,content,media,delivery,sender,key,now());var row=d.one("SELECT seq FROM chat_message WHERE id=?",mid);d.update("UPDATE chat_conversation SET last_seq=?,last_preview=?,updated_at=? WHERE id=?",row.get("seq"),content.substring(0,Math.min(content.length(),180)),now(),cid);return mid;}
    String clientKey(Map<String,Object> in){String key=text(in,"clientKey",8,80);if(!key.matches("[A-Za-z0-9_-]+"))throw error(400,"消息标识格式不正确。");return key;}
    String content(Map<String,Object> in){String value=text(in,"content",1,2000);if(value.getBytes(StandardCharsets.UTF_8).length>4000)throw error(400,"消息内容过长，请分段发送。");return value;}
    @Transactional public Map<String,Object> webSend(String customer,String cid,Map<String,Object> in){var c=d.one("SELECT * FROM chat_conversation WHERE id=? AND channel='WEB' AND openid=? FOR UPDATE",cid,openid(customer));customers.require(customer);store(str(c,"storeId"));String key=clientKey(in),body=content(in);var existing=d.rows("SELECT * FROM chat_message WHERE conversation_id=? AND client_key=?",cid,"web-"+key);if(!existing.isEmpty()){if(!body.equals(str(existing.get(0),"content")))throw error(409,"同一消息标识的内容发生变化，请重新发送。");return existing.get(0);}if("RESOLVED".equals(c.get("status")))throw error(409,"本次咨询已结束，请发起新咨询。");String mid=message(cid,"IN","text",body,null,"RECEIVED","客户","web-"+key);d.update("UPDATE chat_conversation SET last_customer_at=? WHERE id=?",Instant.now().getEpochSecond(),cid);return d.one("SELECT id,seq,delivery_status FROM chat_message WHERE id=?",mid);}
    Map<String,Object> list(Admin a,String store,String status,String q,int page){String scope;if(a.hq()){scope=store;if(!scope.isBlank())a.store(scope);}else{a.store(a.storeId());scope=a.storeId();}String where=" WHERE 1=1";List<Object> args=new ArrayList<>();if(!scope.isBlank()){where+=" AND c.store_id=?";args.add(scope);}if(!status.isBlank()){if(!Set.of("OPEN","ACTIVE","RESOLVED").contains(status))throw error(400,"会话状态不正确。");where+=" AND c.status=?";args.add(status);}if(!q.isBlank()){where+=" AND (c.display_name LIKE ? OR c.last_preview LIKE ? OR EXISTS (SELECT 1 FROM customer_identity qi JOIN customer_account qa ON qa.identity_id=qi.id JOIN customer_profile qp ON qp.id=qa.customer_profile_id WHERE qi.openid=c.openid AND qa.phone_verified_at IS NOT NULL AND qa.profile_consent_at IS NOT NULL AND (qp.phone LIKE ? OR qa.display_name LIKE ?)))";args.add("%"+q.substring(0,Math.min(q.length(),80))+"%");args.add(args.get(args.size()-1));args.add(args.get(args.size()-1));args.add(args.get(args.size()-1));}int total=d.count("SELECT COUNT(*) FROM chat_conversation c"+where,args.toArray());int unread=d.count("SELECT COUNT(*) FROM chat_message m JOIN chat_conversation c ON c.id=m.conversation_id"+where+" AND (m.direction='IN' OR m.direction='SYSTEM' AND m.kind='transfer') AND m.seq>c.read_seq",args.toArray());int actualPage=Math.max(1,Math.min(page,Math.max(1,(total+29)/30)));args.add(30);args.add((actualPage-1)*30);return Map.of("total",total,"unreadTotal",unread,"page",actualPage,"pageSize",30,"items",d.rows("SELECT c.openid,c.id,c.channel,c.store_id,c.display_name,c.status,c.assigned_admin_id,c.assigned_admin_name,c.accepted_at,c.ended_at,c.ended_by,c.last_preview,c.reply_deadline,c.reply_remaining,c.last_seq,c.read_seq,c.updated_at,(SELECT COUNT(*) FROM chat_message m WHERE m.conversation_id=c.id AND (m.direction='IN' OR m.direction='SYSTEM' AND m.kind='transfer') AND m.seq>c.read_seq) unread, s.name store_name FROM chat_conversation c LEFT JOIN store s ON s.id=c.store_id"+where+" ORDER BY c.updated_at DESC,c.id LIMIT ? OFFSET ?",args.toArray()).stream().map(c->{var customer=customers.view(str(c,"openid"));c.remove("openid");c.put("customer",customer);if(bool(customer,"profileComplete"))c.put("displayName",str(customer,"name"));return c;}).toList());}
    @Transactional public void markRead(Admin a,String cid,long through){var c=locked(a,cid);long last=((Number)c.get("lastSeq")).longValue();d.update("UPDATE chat_conversation SET read_seq=GREATEST(read_seq,?) WHERE id=?",Math.min(Math.max(0,through),last),cid);}
    Map<String,Object> unread(Admin a){return d.one("SELECT COUNT(*) unread_total,COALESCE(MAX(m.seq),0) latest_seq FROM chat_message m JOIN chat_conversation c ON c.id=m.conversation_id WHERE (m.direction='IN' OR m.direction='SYSTEM' AND m.kind='transfer') AND m.seq>c.read_seq"+(a.hq()?"":" AND c.store_id=?"),a.hq()?new Object[]{}:new Object[]{a.storeId()});}
    // Read scope/status from the locking read itself. A plain re-read may return
    // a pre-transfer snapshot under MySQL REPEATABLE READ after waiting for a lock.
    Map<String,Object> locked(Admin a,String cid){var c=d.one("SELECT * FROM chat_conversation WHERE id=? FOR UPDATE",cid);a.store(str(c,"storeId"));return c;}
    void receiver(Admin a,Map<String,Object> c){
        if("RESOLVED".equals(c.get("status")))throw error(409,"会话已结束，仅可查看记录。客户再次咨询后需接入新会话。");
        if(!"ACTIVE".equals(c.get("status")))throw error(409,"请先接入会话，再回复或结束对话。");
        if(!a.id().equals(str(c,"assignedAdminId")))throw error(409,"该会话由其他客服接待，请勿重复接入或回复。");
    }
    void noSending(String cid){
        if(d.count("SELECT COUNT(*) FROM chat_message WHERE conversation_id=? AND delivery_status='SENDING' AND created_at>?",cid,java.time.OffsetDateTime.now(ZONE).minusMinutes(2).toString())>0)throw error(409,"回复正在发送，请等待发送结果后再操作。");
        d.update("UPDATE chat_message SET delivery_status='UNKNOWN',error_message='发送过程未返回结果，请核实客户是否收到，避免重复发送。' WHERE conversation_id=? AND delivery_status='SENDING'",cid);
    }
    @Transactional public Map<String,Object> accept(Admin a,String cid){
        a.require("chat:reply");lock();var c=locked(a,cid);
        customers.requireOpenid(str(c,"openid"));
        if("ACTIVE".equals(c.get("status"))&&a.id().equals(str(c,"assignedAdminId")))return adminConversation(a,c);
        if(!"OPEN".equals(c.get("status")))throw error(409,"会话已被其他客服接入或已结束，请刷新会话列表。");
        if(!bool(publicConversation(c),"activeRoute"))throw error(409,"客户已切换咨询门店，请由当前接待门店接入。");
        d.update("UPDATE chat_conversation SET status='ACTIVE',assigned_admin_id=?,assigned_admin_name=?,accepted_at=?,updated_at=? WHERE id=?",a.id(),a.name(),now(),now(),cid);
        d.audit(a,str(c,"storeId"),"chat.accept",cid,"接入客户会话");return adminConversation(a,scoped(a,cid));
    }
    @Transactional public Map<String,Object> end(Admin a,String cid){
        a.require("chat:reply");lock();var c=locked(a,cid);
        if("RESOLVED".equals(c.get("status"))&&a.id().equals(str(c,"assignedAdminId")))return adminConversation(a,c);
        receiver(a,c);noSending(cid);
        d.update("UPDATE chat_conversation SET status='RESOLVED',active_key=NULL,ended_at=?,ended_by=?,read_seq=last_seq,reply_remaining=0,updated_at=? WHERE id=?",now(),a.name(),now(),cid);
        d.audit(a,str(c,"storeId"),"chat.end",cid,"结束客户会话，保留历史记录");return adminConversation(a,scoped(a,cid));
    }
    @Transactional public Map<String,Object> release(Admin a,String cid){
        lock();var c=locked(a,cid);boolean supervisor=a.hq()&&a.permissions().contains("chat:route");
        if(!supervisor){a.require("chat:reply");receiver(a,c);}else if(!"ACTIVE".equals(c.get("status")))throw error(409,"只有接待中的会话可以退回待接入。");
        noSending(cid);d.update("UPDATE chat_conversation SET status='OPEN',assigned_admin_id=NULL,assigned_admin_name=NULL,accepted_at=NULL,updated_at=? WHERE id=?",now(),cid);
        d.audit(a,str(c,"storeId"),"chat.release",cid,"退回待接入，原接待人停止回复");return adminConversation(a,scoped(a,cid));
    }
    @Transactional public void status(Admin a,String cid,String status){
        scoped(a,cid);if(!"RESOLVED".equals(status))throw error(409,"旧会话不能重新打开，请通过接入新会话开始接待。");end(a,cid);
    }
    @Transactional public void route(Admin a,String cid,String store){AdminService.hq(a);store(store);if(store.isBlank())throw error(400,"请选择接待门店。");lock();var c=locked(a,cid);if(!"OPEN".equals(c.get("status")))throw error(409,"仅待接入会话可转交门店，请先退回待接入。");if(!str(c,"storeId").isBlank())throw error(409,"只有总部待分配会话可分流，已有门店会话不会跨店移动。");if(d.count("SELECT COUNT(*) FROM chat_conversation WHERE openid=? AND channel=? AND store_id=? AND active_key='LIVE'",c.get("openid"),c.get("channel"),store)>0)throw error(409,"该客户已有本店会话，请联系本店从原会话接待。");rememberEntry(c,"");d.update("UPDATE chat_conversation SET store_id=?,routing_version=routing_version+1,updated_at=? WHERE id=?",store,now(),cid);d.audit(a,store,"chat.route",cid,"总部转交门店");}
    record Prepared(Map<String,Object> c,String messageId,boolean send,long inboundSeq){}
    Map<String,Object> reply(Admin a,String cid,Map<String,Object> in){return reply(a,cid,in,null);}
    Map<String,Object> reply(Admin a,String cid,Map<String,Object> in,ChatAttachments.Upload upload){String key="admin-"+clientKey(in),body=upload==null?content(in):(upload.kind().equals("image")?"[图片] ":"[视频] ")+upload.name(),kind=upload==null?"text":upload.kind();
        a.require("chat:reply");var stored=new java.util.concurrent.atomic.AtomicReference<Map<String,Object>>();Prepared p;
        try{p=tx.execute(t->{var c=locked(a,cid);var old=d.rows("SELECT * FROM chat_message WHERE conversation_id=? AND client_key=?",cid,key);if(!old.isEmpty()){if(!body.equals(str(old.get(0),"content"))||!kind.equals(str(old.get(0),"kind"))||upload!=null&&!upload.sha().equals(str(d.object(old.get(0).get("attachmentJson")),"sha")))throw error(409,"同一消息标识的内容发生变化，请重新发送。");return new Prepared(c,str(old.get(0),"id"),false,0);}
            customers.requireOpenid(str(c,"openid"));receiver(a,c);
            if("WECHAT".equals(c.get("channel"))){if(d.count("SELECT COUNT(*) FROM chat_route WHERE conversation_id=?",cid)==0)throw error(409,"客户已切换咨询门店，请由当前接待门店回复。");long deadline=((Number)c.get("replyDeadline")).longValue();if(deadline<=Instant.now().getEpochSecond()||integer(c,"replyRemaining",0)<=0)throw error(409,"微信回复窗口或可发条数已用完，请等待客户再次发消息。");d.update("UPDATE chat_conversation SET reply_remaining=reply_remaining-1 WHERE id=?",cid);}
            boolean send="WECHAT".equals(c.get("channel"));long inboundSeq=send?((Number)d.one("SELECT COALESCE(MAX(seq),0) seq FROM chat_message WHERE conversation_id=? AND direction='IN'",cid).get("seq")).longValue():0;
            if(upload!=null)try{stored.set(attachments.store(upload));}catch(java.io.IOException e){throw error(503,"附件保存失败，请稍后重试。");}
            String mid=message(cid,"OUT",kind,body,null,send?"SENDING":"SENT",a.name(),key);
            if(stored.get()!=null)d.update("UPDATE chat_message SET attachment_json=? WHERE id=?",d.stringify(stored.get()),mid);
            d.audit(a,str(c,"storeId"),"chat.reply",mid,upload==null?"发送客户回复":"发送客服"+kind+"附件");return new Prepared(c,mid,send,inboundSeq);});}
        catch(RuntimeException e){if(stored.get()!=null)attachments.discard(stored.get());throw e;}
        if(p.send){
            String state="UNKNOWN",reason="微信返回结果缺少有效错误码，发送结果尚未确认。请先核实客户是否收到，避免重复发送。",category="INVALID_RESULT";boolean notAttempted=false;
            try{
                var result=upload==null?wx.sendCustomerText(str(p.c,"openid"),body):upload.kind().equals("video")?wx.sendCustomerVideoCard(str(p.c,"openid"),attachments.videoCard(p.messageId)):wx.sendCustomerMedia(str(p.c,"openid"),upload);Object value=result==null?null:result.get("errcode");
                if(value instanceof Number number&&number.doubleValue()==number.intValue()){
                    int code=number.intValue();state=code==0?"SENT":"FAILED";reason=code==0?"":WechatGateway.failureReason(code);category="ERRCODE_"+code;
                }
            }catch(WechatGateway.CustomerSendNotAttemptedException e){state="FAILED";reason=e.getMessage();category="NOT_ATTEMPTED";notAttempted=true;}
            catch(WechatGateway.ExchangeException e){reason=e.getReason()+"发送结果尚未确认。请先核实客户是否收到，避免重复发送。";category=e.category;}
            catch(Exception e){reason="客服发送发生异常，发送结果尚未确认。请先核实客户是否收到，避免重复发送。";category="UNEXPECTED_"+e.getClass().getSimpleName();}
            if(!state.equals("SENT"))log.warn("WeChat customer send message={} state={} category={}",p.messageId,state,category);
            String delivery=state,detail=reason;boolean restoreQuota=notAttempted;
            tx.executeWithoutResult(t->{
                d.update("UPDATE chat_message SET delivery_status=?,error_message=? WHERE id=?",delivery,detail,p.messageId);
                if(restoreQuota){
                    d.one("SELECT id FROM chat_conversation WHERE id=? FOR UPDATE",cid);
                    long inboundSeq=((Number)d.one("SELECT COALESCE(MAX(seq),0) seq FROM chat_message WHERE conversation_id=? AND direction='IN'",cid).get("seq")).longValue();
                    if(inboundSeq==p.inboundSeq)d.update("UPDATE chat_conversation SET reply_remaining=reply_remaining+1 WHERE id=? AND status='ACTIVE' AND reply_deadline=? AND last_customer_at=?",cid,p.c.get("replyDeadline"),p.c.get("lastCustomerAt"));
                }
            });
        }
        return attachments.view(d.one("SELECT "+MESSAGE_FIELDS+" FROM chat_message WHERE id=?",p.messageId));
    }
    @Transactional public String receive(Map<String,Object> in){
        String openid=text(in,"FromUserName",1,160),kind=str(in,"MsgType"),event=str(in,"Event");
        if(!Set.of("text","image","video","miniprogrampage","event").contains(kind)||kind.equals("event")&&!event.equals("user_enter_tempsession"))return "IGNORED";
        // A signed callback identifies a WeChat sender, but does not authorize access to customer chat.
        // Old native windows may still send callbacks. Do not create anonymous conversations or receipts.
        if(customers.find(openid).isEmpty())return "PROFILE_REQUIRED";
        String eventId=!str(in,"MsgId").isBlank()?"wx:"+str(in,"MsgId"):"event:"+UUID.nameUUIDFromBytes(d.stringify(in).getBytes(StandardCharsets.UTF_8));if(eventId.length()>160)throw error(400,"消息标识过长。");lock();if(d.count("SELECT COUNT(*) FROM chat_receipt WHERE event_id=?",eventId)>0)return "DUPLICATE";d.update("INSERT INTO chat_receipt VALUES(?,?)",eventId,now());
        long time;try{time=Long.parseLong(str(in,"CreateTime"));}catch(Exception e){throw error(400,"消息时间不正确。");}long current=Instant.now().getEpochSecond();time=Math.min(time,current);
        Map<String,Object> c=null;var routes=d.rows("SELECT r.event_time,c.* FROM chat_route r JOIN chat_conversation c ON c.id=r.conversation_id WHERE r.openid=?",openid);String entry=str(in,"SessionFrom");
        if(kind.equals("event")&&!entry.isBlank()){
            String store=entryStore(openid,entry,current);
            if(store!=null&&(routes.isEmpty()||time>=((Number)routes.get(0).get("eventTime")).longValue()))c=atEntry(openid,"WECHAT",store,routes.isEmpty()?null:routes.get(0));
        }
        if(c==null&&!routes.isEmpty()){c=routes.get(0);if(str(c,"storeId").isBlank())c=routedConversation(openid,"WECHAT",routeTarget(""),c);}
        if(c==null){var last=d.rows("SELECT a.store_id FROM appointment a JOIN customer_identity u ON u.id=a.customer_id WHERE u.openid=? ORDER BY a.created_at DESC LIMIT 1",openid);c=atEntry(openid,"WECHAT",last.isEmpty()?"":str(last.get(0),"storeId"),null);}
        String cid=str(c,"id");c=d.one("SELECT * FROM chat_conversation WHERE id=? FOR UPDATE",cid);
        boolean historical=false;
        if("RESOLVED".equals(c.get("status"))){
            // Entering the native contact window is not a new customer message or an agent handover.
            if(kind.equals("event"))return "ENDED_ENTRY";
            long ended=java.time.OffsetDateTime.parse(str(c,"endedAt")).toEpochSecond();
            historical=time<ended;
            if(!historical){String origin=c.get("entryStoreId")==null?str(c,"storeId"):str(c,"entryStoreId");String old=cid;c=conversation(openid,"WECHAT",routeTarget(origin));cid=str(c,"id");d.update("DELETE FROM chat_entry_binding WHERE conversation_id=?",old);rememberEntry(c,origin);}
        }
        if(!historical){if(routes.isEmpty())d.update("INSERT INTO chat_route VALUES(?,?,?)",openid,cid,time);else if(time>=((Number)routes.get(0).get("eventTime")).longValue())d.update("UPDATE chat_route SET conversation_id=?,event_time=? WHERE openid=?",cid,time,openid);}
        if(kind.equals("event")){long deadline=time+60;if(deadline>((Number)c.get("replyDeadline")).longValue())d.update("UPDATE chat_conversation SET reply_deadline=?,reply_remaining=2,updated_at=? WHERE id=?",deadline,now(),cid);return "ENTRY";}
        String body=kind.equals("text")?str(in,"Content"):kind.equals("image")?"[客户图片]":kind.equals("video")?"[客户视频]":"[小程序卡片] "+str(in,"Title");if(body.length()>16000)throw error(400,"消息内容过长。");message(cid,"IN",kind,body,Set.of("image","video").contains(kind)?text(in,"MediaId",1,512):null,"RECEIVED","客户",null);
        if(historical){d.update("UPDATE chat_conversation SET read_seq=last_seq WHERE id=?",cid);return "HISTORY";}
        if(time>=((Number)c.get("lastCustomerAt")).longValue())d.update("UPDATE chat_conversation SET last_customer_at=?,reply_deadline=?,reply_remaining=5 WHERE id=?",time,time+172800,cid);
        return "STORED";
    }
    byte[] image(Admin a,String cid,String mid){scoped(a,cid);var m=d.one("SELECT media_id FROM chat_message WHERE id=? AND conversation_id=? AND kind='image'",mid,cid);return wx.customerImage(str(m,"mediaId"));}
}
