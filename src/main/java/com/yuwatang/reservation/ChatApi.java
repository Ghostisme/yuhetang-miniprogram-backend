package com.yuwatang.reservation;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import java.util.*;
import static com.yuwatang.reservation.Data.*;

@RestController
class ChatApi {
    private static final org.slf4j.Logger log=org.slf4j.LoggerFactory.getLogger(ChatApi.class);
    final ChatService chat;final AuthService auth;final WechatMessageCodec codec;final ChatAttachments attachments;final ChatTransfers transfers;
    ChatApi(ChatService c,AuthService a,WechatMessageCodec w,ChatAttachments attachments,ChatTransfers transfers){chat=c;auth=a;codec=w;this.attachments=attachments;this.transfers=transfers;}
    @GetMapping(value="/api/wechat/customer-service",produces="text/plain")String verify(@RequestParam String signature,@RequestParam String timestamp,@RequestParam String nonce,@RequestParam String echostr){codec.verify(signature,timestamp,nonce,null);if(echostr.length()>1000)throw error(400,"校验内容过长。");return echostr;}
    @PostMapping(value="/api/wechat/customer-service",produces="text/plain")String receive(@RequestBody String body,@RequestParam(required=false)String signature,@RequestParam(required=false)String msg_signature,@RequestParam String timestamp,@RequestParam String nonce){
        String type="unverified",event="unverified";
        try{
            var payload=codec.decode(body,signature,msg_signature,timestamp,nonce);
            type=diagnosticValue(str(payload,"MsgType"),Set.of("text","image","video","miniprogrampage","event"));
            event=diagnosticValue(str(payload,"Event"),Set.of("user_enter_tempsession","yht_diagnostic_probe"));
            String outcome=chat.receive(payload);
            log.info("WeChat callback type={} event={} outcome={}",type,event,outcome);
            return "success";
        }catch(org.springframework.web.server.ResponseStatusException e){
            log.warn("WeChat callback type={} event={} outcome=REJECTED http={}",type,event,e.getStatusCode().value());throw e;
        }catch(RuntimeException e){
            log.warn("WeChat callback type={} event={} outcome=ERROR exception={}",type,event,e.getClass().getSimpleName());throw e;
        }
    }
    static String diagnosticValue(String value,Set<String> allowed){return value.isBlank()?"none":allowed.contains(value)?value:"other";}
    @PostMapping("/api/me/chat/entry")Map<String,Object> entry(HttpServletRequest r,@RequestBody Map<String,Object> in){return chat.entry(auth.customer(r),str(in,"storeId"));}
    @PostMapping("/api/me/chats")Map<String,Object> open(HttpServletRequest r,@RequestBody Map<String,Object> in){return chat.webOpen(auth.customer(r),str(in,"storeId"));}
    @GetMapping("/api/me/chats/{id}/messages")Map<String,Object> mine(HttpServletRequest r,@PathVariable String id,@RequestParam(defaultValue="0")long after,@RequestParam(defaultValue="0")long before){var c=chat.owned(auth.customer(r),id);return Map.of("conversation",chat.publicConversation(c),"items",chat.messages(id,after,before));}
    @PostMapping("/api/me/chats/{id}/restart")Map<String,Object> restart(HttpServletRequest r,@PathVariable String id){return chat.webRestart(auth.customer(r),id);}
    @PostMapping("/api/me/chats/{id}/messages")Map<String,Object> send(HttpServletRequest r,@PathVariable String id,@RequestBody Map<String,Object> in){return chat.webSend(auth.customer(r),id,in);}
    @GetMapping("/api/admin/chats")@Permit("chat:read")Map<String,Object> list(HttpServletRequest r,@RequestParam(defaultValue="")String storeId,@RequestParam(defaultValue="")String status,@RequestParam(defaultValue="")String q,@RequestParam(defaultValue="1")int page){return chat.list(auth.admin(r),storeId,status,q,page);}
    @GetMapping("/api/admin/chat-routing")@Permit("chat:routing-config")Map<String,Object> routingConfig(HttpServletRequest r){return chat.routingConfig(auth.admin(r));}
    @PutMapping("/api/admin/chat-routing")@Permit("chat:routing-config")Map<String,Object> saveRoutingConfig(HttpServletRequest r,@RequestBody Map<String,Object> in){return chat.saveRoutingConfig(auth.admin(r),str(in,"storeId"));}
    @PostMapping("/api/admin/chat-routing/apply")@Permit("chat:routing-config")Map<String,Object> applyRoutingConfig(HttpServletRequest r){return chat.applyDefaultStore(auth.admin(r));}
    @GetMapping("/api/admin/chat-routing/operators")@Permit("chat:routing-config")Map<String,Object> operators(HttpServletRequest r,@RequestParam(defaultValue="")String storeId,@RequestParam(defaultValue="")String q,@RequestParam(defaultValue="1")int page){return transfers.operators(auth.admin(r),storeId,q,page);}
    @PutMapping("/api/admin/chat-routing/operators/{id}")@Permit("chat:routing-config")Map<String,Object> grant(HttpServletRequest r,@PathVariable String id,@RequestBody Map<String,Object> in){return transfers.grant(auth.admin(r),id,in);}
    @GetMapping("/api/admin/chat-transfers")@Permit("chat:read")Map<String,Object> transfers(HttpServletRequest r,@RequestParam(defaultValue="")String storeId,@RequestParam(defaultValue="1")int page){return transfers.history(auth.admin(r),storeId,page);}
    @GetMapping("/api/admin/chats/{id}/transfer-targets")@Permit("chat:transfer")List<Map<String,Object>> transferTargets(HttpServletRequest r,@PathVariable String id){return transfers.targets(auth.admin(r),id);}
    @PostMapping("/api/admin/chats/{id}/transfer")@Permit("chat:transfer")Map<String,Object> transfer(HttpServletRequest r,@PathVariable String id,@RequestBody Map<String,Object> in){return transfers.transfer(auth.admin(r),id,in);}
    @GetMapping("/api/admin/chats/unread")@Permit("chat:read")Map<String,Object> unread(HttpServletRequest r){return chat.unread(auth.admin(r));}
    @GetMapping("/api/admin/chats/{id}/messages")@Permit("chat:read")Map<String,Object> messages(HttpServletRequest r,@PathVariable String id,@RequestParam(defaultValue="0")long after,@RequestParam(defaultValue="0")long before){return chat.adminThread(auth.admin(r),id,after,before);}
    @PostMapping("/api/admin/chats/{id}/accept")@Permit("chat:reply")Map<String,Object> accept(HttpServletRequest r,@PathVariable String id){return chat.accept(auth.admin(r),id);}
    @PostMapping("/api/admin/chats/{id}/end")@Permit("chat:reply")Map<String,Object> end(HttpServletRequest r,@PathVariable String id){return chat.end(auth.admin(r),id);}
    @PostMapping("/api/admin/chats/{id}/release")@Permit("chat:read")Map<String,Object> release(HttpServletRequest r,@PathVariable String id){return chat.release(auth.admin(r),id);}
    @PostMapping("/api/admin/chats/{id}/messages")@Permit("chat:reply")Map<String,Object> reply(HttpServletRequest r,@PathVariable String id,@RequestBody Map<String,Object> in){return chat.reply(auth.admin(r),id,in);}
    @PostMapping(value="/api/admin/chats/{id}/attachments",consumes="multipart/form-data")@Permit("chat:reply")Map<String,Object> attachment(HttpServletRequest r,@PathVariable String id,@RequestPart org.springframework.web.multipart.MultipartFile file,@RequestPart(required=false)org.springframework.web.multipart.MultipartFile thumbnail,@RequestParam String clientKey)throws java.io.IOException{
        var actor=auth.admin(r);chat.scoped(actor,id);
        return chat.reply(actor,id,Map.of("clientKey",clientKey),attachments.validate(file,thumbnail));
    }
    @GetMapping("/api/chat-media/{id}/watch")ResponseEntity<String> attachmentVideo(@PathVariable String id,@RequestParam String ticket){return attachments.watch(id,ticket);}
    @GetMapping("/api/chat-media/{id}/{part}")ResponseEntity<org.springframework.core.io.Resource> attachmentData(@PathVariable String id,@PathVariable String part,@RequestParam String ticket)throws java.io.IOException{return attachments.read(id,part,ticket);}
    @PatchMapping("/api/admin/chats/{id}/read")@Permit("chat:read")Map<String,Object> read(HttpServletRequest r,@PathVariable String id,@RequestBody Map<String,Object> in){long seq;try{seq=Long.parseLong(str(in,"throughSeq"));}catch(Exception e){throw error(400,"消息序号不正确。");}chat.markRead(auth.admin(r),id,seq);return Map.of("saved",true);}
    @PatchMapping("/api/admin/chats/{id}/status")@Permit("chat:reply")Map<String,Object> status(HttpServletRequest r,@PathVariable String id,@RequestBody Map<String,Object> in){chat.status(auth.admin(r),id,str(in,"status"));return Map.of("saved",true);}
    @PatchMapping("/api/admin/chats/{id}/route")@Permit("chat:route")Map<String,Object> route(HttpServletRequest r,@PathVariable String id,@RequestBody Map<String,Object> in){chat.route(auth.admin(r),id,str(in,"storeId"));return Map.of("saved",true);}
    @GetMapping("/api/admin/chats/{id}/messages/{mid}/image")@Permit("chat:read")ResponseEntity<byte[]> image(HttpServletRequest r,@PathVariable String id,@PathVariable String mid){byte[] bytes=chat.image(auth.admin(r),id,mid);return ResponseEntity.ok().header("Content-Type","application/octet-stream").header("Content-Disposition","attachment; filename=customer-image").header("X-Content-Type-Options","nosniff").body(bytes);}
}
