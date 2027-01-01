package com.yuwatang.reservation;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.*;
import static com.yuwatang.reservation.Data.*;

/** Scoped handovers; a transfer grant never changes an account's store/data scope. */
@Service
class ChatTransfers {
    final Data d;final ChatService chat;final ChatCustomers customers;
    ChatTransfers(Data d,ChatService chat,ChatCustomers customers){this.d=d;this.chat=chat;this.customers=customers;}

    static boolean allowed(Admin a,Map<String,Object> c,boolean activeRoute){
        return a.permissions().contains("chat:transfer")&&a.permissions().contains("chat:read")
            &&activeRoute&&("OPEN".equals(c.get("status"))||"ACTIVE".equals(c.get("status"))
            &&(a.id().equals(str(c,"assignedAdminId"))||a.hq()&&a.permissions().contains("chat:route")));
    }
    static Set<String> rolePermissions(Data d,String user){
        Set<String> out=new HashSet<>();
        for(var p:d.rows("SELECT DISTINCT rp.permission_code FROM role_permission rp JOIN user_role ur ON ur.role_id=rp.role_id WHERE ur.user_id=?",user))out.add(str(p,"permissionCode"));
        return out;
    }
    static boolean granted(Data d,String user,String store,Set<String> permissions){
        return !store.isBlank()&&permissions.containsAll(Set.of("chat:read","chat:reply"))
            &&d.count("SELECT COUNT(*) FROM chat_transfer_grant g JOIN store s ON s.id=g.store_id WHERE g.user_id=? AND g.store_id=? AND s.enabled=TRUE",user,store)==1;
    }
    String storeName(String store){var rows=d.rows("SELECT name FROM store WHERE id=?",store);return rows.isEmpty()?(store.isBlank()?"总部客服":store):str(rows.get(0),"name");}

    List<Map<String,Object>> targets(Admin a,String cid){
        a.require("chat:transfer");var c=chat.scoped(a,cid);
        if(!allowed(a,c,bool(chat.publicConversation(c),"activeRoute")))throw error(409,"当前会话不可转接；仅待接入或本人接待中的会话可以转接。");
        // Names and IDs only. Do not grant access to foreign store profiles or customers.
        return d.rows("SELECT id,name FROM store WHERE enabled=TRUE AND id<>? ORDER BY name,id",str(c,"storeId"));
    }

    @Transactional public Map<String,Object> transfer(Admin a,String cid,Map<String,Object> in){
        a.require("chat:transfer");a.require("chat:read");
        String request=text(in,"requestId",8,80),target=text(in,"storeId",1,64),reason=text(in,"reason",0,500);
        if(!request.matches("[A-Za-z0-9_-]+")||!in.containsKey("expectedVersion"))throw error(400,"转接请求标识不正确，请刷新后重试。");
        int version=integer(in,"expectedVersion",-1);
        chat.lock();
        var previous=d.rows("SELECT * FROM chat_transfer WHERE actor_id=? AND request_id=?",a.id(),request);
        if(!previous.isEmpty()){
            var old=previous.get(0);
            if(!cid.equals(str(old,"conversationId"))||!target.equals(str(old,"toStoreId"))||!reason.equals(str(old,"reason"))||version+1!=integer(old,"routingVersion",0))throw error(409,"同一转接请求的内容发生变化，请刷新后重试。");
            a.store(str(old,"fromStoreId"));
            return old; // A retry gets its own receipt, never the foreign conversation.
        }
        var c=chat.locked(a,cid);String source=str(c,"storeId");
        if(version!=integer(c,"routingVersion",0))throw error(409,"会话归属已发生变化，请刷新后重新转接。");
        if(!allowed(a,c,bool(chat.publicConversation(c),"activeRoute")))throw error(409,"当前会话不可转接；仅待接入或本人接待中的会话可以转接。");
        if(source.equals(target))throw error(400,"目标门店不能与当前接待门店相同。");
        if(d.count("SELECT COUNT(*) FROM store WHERE id=? AND enabled=TRUE",target)!=1)throw error(400,"请选择启用中的目标门店。");
        if(d.count("SELECT COUNT(*) FROM chat_conversation WHERE openid=? AND channel=? AND store_id=? AND active_key='LIVE' AND id<>?",c.get("openid"),c.get("channel"),target,cid)>0)throw error(409,"该客户在目标门店已有未结束会话，请先协调处理；本次未转接，也不会自动合并记录。");
        chat.noSending(cid);
        if(c.get("entryStoreId")==null)chat.rememberEntry(c,source.equals(chat.defaultStoreId())?"":source);
        chat.bindEntryIfAvailable(c,source);
        // Existing/default-entry clients may still carry the old default store ID.
        if(source.equals(chat.defaultStoreId()))chat.bindEntryIfAvailable(c,"");
        String fromName=storeName(source),toName=storeName(target),tid=id(),time=now();var profile=customers.view(str(c,"openid"));String customerName=bool(profile,"profileComplete")?str(profile,"name"):str(c,"displayName");
        d.update("INSERT INTO chat_transfer(id,request_id,conversation_id,from_store_id,from_store_name,to_store_id,to_store_name,actor_id,actor_name,customer_name,reason,routing_version,created_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)",tid,request,cid,source,fromName,target,toName,a.id(),a.name(),customerName,reason,version+1,time);
        d.update("UPDATE chat_conversation SET store_id=?,status='OPEN',assigned_admin_id=NULL,assigned_admin_name=NULL,accepted_at=NULL,routing_version=routing_version+1,updated_at=? WHERE id=?",target,time,cid);
        // A fresh sequence wakes the receiving store even if every customer message
        // was read by the former store. SYSTEM messages never reach customer APIs.
        chat.message(cid,"SYSTEM","transfer",fromName+" → "+toName+" · "+a.name()+(reason.isBlank()?"":"\n转接说明："+reason),null,"RECEIVED",a.name(),"transfer-"+tid);
        d.update("UPDATE chat_conversation SET last_preview=? WHERE id=?",str(c,"lastPreview"),cid);
        String detail=fromName+" → "+toName+(reason.isBlank()?"":"；"+reason);
        d.audit(a,source,"chat.transfer.out",cid,detail);d.audit(a,target,"chat.transfer.in",cid,detail);
        return d.one("SELECT * FROM chat_transfer WHERE id=?",tid);
    }

    Map<String,Object> history(Admin a,String requested,int page){
        a.require("chat:read");String store=a.hq()?requested:a.storeId();
        if(!a.hq()&&!requested.isBlank())a.store(requested);
        String where=store.isBlank()?"":" WHERE from_store_id=? OR to_store_id=?";Object[] args=store.isBlank()?new Object[]{}:new Object[]{store,store};
        int total=d.count("SELECT COUNT(*) FROM chat_transfer"+where,args),actual=Math.max(1,Math.min(page,Math.max(1,(total+11)/12)));
        var params=new ArrayList<>(Arrays.asList(args));params.add(12);params.add((actual-1)*12);
        return Map.of("items",d.rows("SELECT id,conversation_id,from_store_id,from_store_name,to_store_id,to_store_name,actor_name,customer_name,reason,created_at FROM chat_transfer"+where+" ORDER BY created_at DESC,id DESC LIMIT ? OFFSET ?",params.toArray()),"total",total,"page",actual,"pageSize",12);
    }

    Map<String,Object> operators(Admin a,String store,String search,int page){
        chat.requireRoutingAdmin(a);if(search.length()>80)throw error(400,"搜索内容过长。");
        String where=" WHERE u.store_id IS NOT NULL AND u.store_id<>''";List<Object> args=new ArrayList<>();
        if(!store.isBlank()){where+=" AND u.store_id=?";args.add(store);}
        if(!search.isBlank()){where+=" AND (u.username LIKE ? OR u.display_name LIKE ?)";String q="%"+search.trim().replace("%","").replace("_","")+"%";args.add(q);args.add(q);}
        int total=d.count("SELECT COUNT(*) FROM app_user u"+where,args.toArray()),actual=Math.max(1,Math.min(page,Math.max(1,(total+11)/12)));
        args.add(12);args.add((actual-1)*12);
        var rows=d.rows("SELECT u.id,u.username,u.display_name,u.store_id,u.enabled,s.name store_name,s.enabled store_enabled FROM app_user u LEFT JOIN store s ON s.id=u.store_id"+where+" ORDER BY u.store_id,u.username,u.id LIMIT ? OFFSET ?",args.toArray());
        for(var u:rows){
            var permissions=rolePermissions(d,str(u,"id"));boolean eligible=bool(u,"enabled")&&bool(u,"storeEnabled")&&permissions.containsAll(Set.of("chat:read","chat:reply"));
            boolean direct=d.count("SELECT COUNT(*) FROM chat_transfer_grant WHERE user_id=? AND store_id=?",u.get("id"),u.get("storeId"))==1,role=permissions.contains("chat:transfer");
            u.put("eligible",eligible);u.put("directGranted",direct);u.put("roleGranted",role);u.put("canTransfer",eligible&&(role||direct));
        }
        return Map.of("items",rows,"total",total,"page",actual,"pageSize",12);
    }

    @Transactional public Map<String,Object> grant(Admin a,String user,Map<String,Object> in){
        chat.requireRoutingAdmin(a);if(!(in.get("enabled") instanceof Boolean enabled))throw error(400,"请选择是否允许跨店转接。");
        var u=d.one("SELECT id,store_id,enabled FROM app_user WHERE id=? FOR UPDATE",user);String store=str(u,"storeId");
        if(store.isBlank()||!in.containsKey("storeId")||!store.equals(str(in,"storeId")))throw error(409,"账号所属门店已变化，请刷新授权名单。");
        var permissions=rolePermissions(d,user);
        if(permissions.contains("chat:transfer"))throw error(409,"该账号已通过角色获得转接权限，请在角色与权限中调整，不能通过账号授权覆盖。");
        if(enabled&&(!bool(u,"enabled")||!permissions.containsAll(Set.of("chat:read","chat:reply"))||d.count("SELECT COUNT(*) FROM store WHERE id=? AND enabled=TRUE",store)!=1))throw error(400,"请先启用门店与账号，并赋予客户会话查看、回复权限。");
        d.update("DELETE FROM chat_transfer_grant WHERE user_id=?",user);
        if(enabled)d.update("INSERT INTO chat_transfer_grant(user_id,store_id,granted_by,updated_at) VALUES(?,?,?,?)",user,store,a.id(),now());
        d.audit(a,store,"chat.transfer.grant",user,enabled?"允许该账号跨店转接本店客户会话":"取消该账号跨店转接授权");
        return Map.of("saved",true,"enabled",enabled);
    }
}
