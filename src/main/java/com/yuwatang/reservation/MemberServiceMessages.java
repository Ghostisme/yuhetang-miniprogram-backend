package com.yuwatang.reservation;

import com.github.benmanes.caffeine.cache.*;
import java.security.SecureRandom;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import static com.yuwatang.reservation.Data.*;

/** Customer balance lookup in the official account. Independent of mini-program chat and staff OAuth. */
@Service
class MemberServiceMessages {
    final Data d;final MemberWallets wallets;final TransactionTemplate tx;final WechatMessageCodec codec;final ServiceAutoReplies replies;
    final String appId;final boolean enabled;
    final SecureRandom random=new SecureRandom();
    final Cache<String,AtomicInteger> limits=Caffeine.newBuilder().maximumSize(20000).expireAfterWrite(Duration.ofMinutes(1)).build();
    MemberServiceMessages(Data d,MemberWallets wallets,PlatformTransactionManager tm,ServiceAutoReplies replies,
            @Value("${app.wechat.service-app-id:}")String appId,
            @Value("${app.wechat.service-message-token:}")String token,
            @Value("${app.wechat.service-message-aes-key:}")String key,
            @Value("${app.wechat.service-message-allow-plaintext:false}")boolean plain){
        this.d=d;this.wallets=wallets;this.replies=replies;tx=new TransactionTemplate(tm);this.appId=appId;
        codec=new WechatMessageCodec(d,token,key,appId,plain);
        enabled=!appId.isBlank()&&token.matches("[a-zA-Z0-9]{3,32}")&&(plain||key.matches("[A-Za-z0-9+/]{43}"));
    }
    Map<String,Object> binding(String identity){
        var account=wallets.verified(identity);
        return Map.of("available",enabled,"bound",validBindingForProfile(str(account,"customerProfileId")),"expiresIn",300);
    }
    boolean validBindingForProfile(String profile){
        return d.rows("SELECT b.phone_snapshot,a.authorized_phone,a.phone_verified_at,p.phone FROM member_service_binding b JOIN customer_account a ON a.identity_id=b.identity_id JOIN customer_profile p ON p.id=a.customer_profile_id WHERE b.app_id=? AND b.customer_profile_id=? AND b.customer_profile_id=a.customer_profile_id",appId,profile).stream().anyMatch(MemberServiceMessages::validSnapshot);
    }
    static boolean validSnapshot(Map<String,Object> row){String phone=MemberPhone.authorized(row);return !phone.isBlank()&&phone.equals(str(row,"phoneSnapshot"));}
    void limit(String key,int ceiling){if(limits.get(key,ignored->new AtomicInteger()).incrementAndGet()>ceiling)throw error(429,"操作较频繁，请稍后再试。");}
    Map<String,Object> code(String identity){
        if(!enabled)throw error(409,"服务号余额查询尚未启用，请联系门店。");
        limit("issue:"+identity,5);
        return tx.execute(status->{
            MemberMatching.lock(d);
            new BookingLocks(d).acquire("member-service:"+appId);
            var current=wallets.verified(identity);String pid=str(current,"customerProfileId");
            d.update("DELETE FROM member_service_code WHERE (app_id=? AND customer_profile_id=?) OR expires_epoch<?",appId,pid,Instant.now().minusSeconds(600).getEpochSecond());
            String alphabet="ABCDEFGHJKMNPQRSTUVWXYZ23456789";StringBuilder code=new StringBuilder();for(int i=0;i<12;i++)code.append(alphabet.charAt(random.nextInt(alphabet.length())));
            long expires=Instant.now().plusSeconds(300).getEpochSecond();String hash=CustomerProfiles.digest(appId+":"+code);
            d.update("INSERT INTO member_service_code VALUES(?,?,?,?,?,?,?)",hash,appId,identity,pid,current.get("phone"),expires,false);
            return Map.of("command","绑定 "+code,"expiresIn",300,"expiresAt",Instant.ofEpochSecond(expires).toString());
        });
    }
    Map<String,Object> unbind(String identity){
        return tx.execute(status->{
            MemberMatching.lock(d);
            new BookingLocks(d).acquire("member-service:"+appId);var account=wallets.verified(identity);
            d.update("DELETE FROM member_service_binding WHERE app_id=? AND customer_profile_id=?",appId,account.get("customerProfileId"));
            d.update("DELETE FROM member_service_code WHERE app_id=? AND customer_profile_id=?",appId,account.get("customerProfileId"));return Map.of("saved",true);
        });
    }
    String handle(Map<String,Object> message){
        String from=text(message,"FromUserName",1,160),to=text(message,"ToUserName",1,160),type=str(message,"MsgType");
        if(!Set.of("text","event").contains(type))return "";
        String event=str(message,"Event");
        // Do not interpret image/file data as commands. Original MsgId is stable across WeChat retries.
        String receipt=CustomerProfiles.digest(appId+":"+from+":"+(str(message,"MsgId").isBlank()?d.stringify(new TreeMap<>(message)):str(message,"MsgId")));
        return tx.execute(status->{
            // A single ordered guard covers code consumption, binding and retry receipts together.
            MemberMatching.lock(d);
            new BookingLocks(d).acquire("member-service:"+appId);
            long epoch=Instant.now().getEpochSecond();var previous=d.rows("SELECT reply_text FROM member_service_receipt WHERE receipt_key=? AND expires_epoch>=?",receipt,epoch);
            if(!previous.isEmpty())return str(previous.get(0),"replyText");
            d.update("DELETE FROM member_service_receipt WHERE expires_epoch<?",epoch);
            limit("receive:"+from,30);
            var config=replies.config();
            String command=java.text.Normalizer.normalize(str(message,"Content"),java.text.Normalizer.Form.NFKC).strip(),reply="",rule="未匹配",trigger=type.equals("text")?"TEXT":"EVENT";
            if(type.equals("event")){
                if(event.equalsIgnoreCase("unsubscribe")){d.update("DELETE FROM member_service_binding WHERE app_id=? AND openid=?",appId,from);rule="取消关注并解除余额绑定";trigger="UNSUBSCRIBE";}
                else if(event.equalsIgnoreCase("CLICK")&&str(message,"EventKey").equals("MEMBER_BALANCE")){reply=balance(from,config);rule=replies.match(config,"MENU","","MEMBER_BALANCE").name();trigger="MENU";}
                else {var matched=replies.match(config,event.equalsIgnoreCase("subscribe")?"SUBSCRIBE":event.equalsIgnoreCase("CLICK")?"MENU":"OTHER","",str(message,"EventKey"));reply=matched.content();rule=matched.name();trigger=matched.trigger();}
            }else if(command.matches("(?i)绑定\\s*[A-Z2-9]{12}"))reply=bind(from,command.replaceFirst("^绑定\\s*","").toUpperCase(Locale.ROOT),config);
            else if(ServiceAutoReplies.balanceCommand(command)){reply=balance(from,config);rule=replies.match(config,"TEXT",command,"").name();trigger="SYSTEM";}
            else if(Set.of("解绑","解除绑定").contains(command)){d.update("DELETE FROM member_service_binding WHERE app_id=? AND openid=?",appId,from);reply="服务号余额查询已解绑。再次查询请在小程序中重新生成绑定码。";}
            else if(command.startsWith("绑定"))reply="绑定口令格式不正确，请复制小程序“会员余额 → 服务号查询”中新生成的完整口令，5分钟内发送。";
            else {var matched=replies.match(config,"TEXT",command,"");reply=matched.content();rule=matched.name();}
            if(type.equals("text")&&ServiceAutoReplies.systemCommand(command)&&!ServiceAutoReplies.balanceCommand(command)){rule="系统会员指令";trigger="SYSTEM";}
            replies.record(receipt,trigger,rule,!reply.isBlank());
            // Retry receipts and the passive reply are committed together; configuration edits
            // never change an already processed message or replay its binding side effects.
            String xml=reply.isBlank()?"":textXml(from,to,reply);
            d.update("INSERT INTO member_service_receipt VALUES(?,?,?)",receipt,xml,epoch+600);return xml;
        });
    }
    String bind(String openid,String code,Map<String,Object> config){
        limit("bind:"+openid,5);
        String hash=CustomerProfiles.digest(appId+":"+code);
        var codes=d.rows("SELECT * FROM member_service_code WHERE code_hash=? AND app_id=? AND used=FALSE AND expires_epoch>=?",hash,appId,Instant.now().getEpochSecond());
        if(codes.isEmpty())return "绑定口令已失效或不正确，请在小程序中重新生成。";
        var c=codes.get(0);String pid=str(c,"customerProfileId");
        var accounts=d.rows("SELECT a.customer_profile_id,a.authorized_phone,a.phone_verified_at,p.phone FROM customer_account a JOIN customer_profile p ON p.id=a.customer_profile_id WHERE a.identity_id=? AND a.phone_verified_at IS NOT NULL AND a.phone_verified_at<>''",c.get("identityId"));
        if(accounts.isEmpty()||!pid.equals(str(accounts.get(0),"customerProfileId"))||!str(c,"phoneSnapshot").equals(MemberPhone.authorized(accounts.get(0))))return "手机号资料已变化，请在小程序中重新核实手机号并生成绑定口令。";
        var old=d.rows("SELECT customer_profile_id FROM member_service_binding WHERE app_id=? AND openid=?",appId,openid);
        if(!old.isEmpty()&&!pid.equals(str(old.get(0),"customerProfileId")))return "此微信已绑定其他会员档案。请先发送“解绑”，再重新绑定。";
        if(d.update("UPDATE member_service_code SET used=TRUE WHERE code_hash=? AND used=FALSE",hash)!=1)return "绑定口令已使用，请重新生成。";
        d.update("DELETE FROM member_service_binding WHERE app_id=? AND customer_profile_id=?",appId,pid);
        d.update("INSERT INTO member_service_binding VALUES(?,?,?,?,?,?)",appId,openid,pid,c.get("identityId"),c.get("phoneSnapshot"),now());
        return (replies.match(config,"TEXT","余额","").system()?"绑定成功。以后发送“余额”即可查询您的会员账户。":"绑定成功。")+"\n"+balance(openid,config);
    }
    String balance(String openid,Map<String,Object> config){
        var configured=replies.match(config,"TEXT","余额","");
        if(!configured.system())return configured.content();
        var bindings=d.rows("SELECT b.customer_profile_id,b.phone_snapshot,a.authorized_phone,a.phone_verified_at,p.phone FROM member_service_binding b JOIN customer_account a ON a.identity_id=b.identity_id JOIN customer_profile p ON p.id=a.customer_profile_id WHERE b.app_id=? AND b.openid=? AND b.customer_profile_id=a.customer_profile_id",appId,openid).stream().filter(MemberServiceMessages::validSnapshot).toList();
        if(bindings.isEmpty())return "为保护会员资料，请先进入裕和堂预约小程序，打开“我的预约 → 个人资料 → 会员余额 → 服务号查询”，复制绑定口令并发送到本服务号。绑定后发送“余额”即可查询。";
        String pid=str(bindings.get(0),"customerProfileId");
        if(wallets.source.ku52())return sourceBalance(pid);
        var accounts=wallets.accounts(pid,"",false);
        if(accounts.isEmpty()){
            boolean member=bool(d.one("SELECT member_verified FROM customer_profile WHERE id=?",pid),"memberVerified");
            return member?"您的会员身份已确认，余额账户尚未迁入新系统。请联系门店核对原账户；暂未录入不代表余额为0。账户迁入后可直接发送“余额”查询，无需重新绑定。"
                :"您的会员资料尚未在新系统完成核对。原会员资料正在分批迁移，请联系门店核实；这不代表您不是会员，也不代表余额为0。账户迁入后可直接发送“余额”查询，无需重新绑定。";
        }
        StringBuilder answer=new StringBuilder("裕和堂 YU Health · 会员余额\n");
        // Bound reply size. The mini program always lists every account with pagination for its ledger.
        for(int i=0;i<Math.min(accounts.size(),6);i++){var w=accounts.get(i);answer.append(str(w,"storeName")).append(" · ").append(str(w,"label")).append("：¥").append(MemberWallets.yuan(MemberWallets.number(w,"balanceFen"))).append("\n");}
        if(accounts.size()>6)answer.append("其余账户请在小程序中查看。\n");
        return answer.append("仅显示已迁入并核对的账户，其他账户请联系门店核对。\n查询时间：").append(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").format(ZonedDateTime.now(ZONE))).append("\n余额由门店后台维护，充值和消费明细请在小程序中查看。").toString();
    }
    @SuppressWarnings("unchecked") String sourceBalance(String pid){
        wallets.sync.touch(pid);var lookup=wallets.lookup(pid,"",false);var status=wallets.sync.status(pid);
        var accounts=(List<Map<String,Object>>)lookup.get("accounts");
        if(!bool(status,"enabled"))return "会员余额目前以酷鼠为准，酷鼠查询连接尚未配置，请联系门店核实。暂未查到不代表余额为0。";
        if(accounts.isEmpty())return "READY".equals(str(status,"state"))?"酷鼠最近一次查询未发现可用储值卡。详情请联系门店核实。":"酷鼠会员数据正在查询或暂时不可用，请稍后在小程序查看；暂未查到不代表没有余额。";
        if(Boolean.FALSE.equals(lookup.get("balanceCurrent"))){
            if("SOURCE_TOTAL_MISMATCH".equals(str(status,"lastError")))return "酷鼠会员账户总额与储值卡明细合计不一致，系统已暂停返回金额并保留上次数据。请以酷鼠当前查询结果为准，待核对同步恢复后再查询。";
            return "酷鼠最新余额尚未核对完成，系统暂不返回上次同步金额以免造成误差。请稍后再查，或以酷鼠当前查询结果为准。";
        }
        var answer=new StringBuilder("裕和堂 YU Health · 会员余额（酷鼠）\n");
        for(int i=0;i<Math.min(accounts.size(),6);i++){var w=accounts.get(i);answer.append(str(w,"storeName")).append(" · ").append(str(w,"label")).append("：¥").append(MemberWallets.yuan(MemberWallets.number(w,"balanceFen"))).append("\n");}
        return answer.append(accounts.size()>6?"其余卡请在小程序查看。\n":"").append("数据来自酷鼠最近一次成功同步，不是本地独立账本。\n同步时间：").append(str(status,"lastSuccess")).append("\n最新变动请以酷鼠和门店核实结果为准。").toString();
    }
    static String cdata(String value){return "<![CDATA["+value.replace("]]>","]]]]><![CDATA[>")+"]]>";}
    static String textXml(String to,String from,String content){return "<xml><ToUserName>"+cdata(to)+"</ToUserName><FromUserName>"+cdata(from)+"</FromUserName><CreateTime>"+Instant.now().getEpochSecond()+"</CreateTime><MsgType><![CDATA[text]]></MsgType><Content>"+cdata(content)+"</Content></xml>";}
}
