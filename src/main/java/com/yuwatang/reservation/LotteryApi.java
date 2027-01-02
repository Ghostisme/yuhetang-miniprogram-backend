package com.yuwatang.reservation;

import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import static com.yuwatang.reservation.Data.*;

/** Event content by scene code, plus check-in from the standalone H5 page or a signed-in mini program customer. */
@RestController @RequestMapping("/api")
class LotteryApi {
    final AuthService auth; final LotteryService lottery; final Data d;
    LotteryApi(AuthService auth, LotteryService lottery, Data d) { this.auth = auth; this.lottery = lottery; this.d = d; }

    @GetMapping("/lottery/{scene}") Map<String,Object> event(@PathVariable String scene) { return lottery.publicView(scene); }
    /** Participant ids are random UUIDs that are only handed out to headquarters and checked-in screens. */
    @GetMapping("/lottery-avatars/{id}") ResponseEntity<byte[]> avatar(@PathVariable String id) {
        var row = d.one("SELECT * FROM lottery_avatar WHERE participant_id=?", id);
        return ResponseEntity.ok().contentType(MediaType.parseMediaType(str(row, "mime")))
            .cacheControl(CacheControl.maxAge(1, TimeUnit.HOURS).cachePrivate()).body(Base64.getDecoder().decode(str(row, "contentBase64")));
    }
    // ---------- Standalone H5 page. Outside /api/me so the mini program's launch mode does not close event check-in. ----------
    @PostMapping("/lottery/{scene}/session") Map<String,Object> webSession(@PathVariable String scene) {
        lottery.eventByScene(scene);
        return auth.lotterySession();
    }
    @GetMapping("/lottery/{scene}/mine") Map<String,Object> webMine(HttpServletRequest request, @PathVariable String scene) {
        return lottery.mine(scene, auth.lotteryGuest(request));
    }
    @GetMapping("/lottery/{scene}/people") Map<String,Object> webPeople(HttpServletRequest request, @PathVariable String scene,
            @RequestParam(defaultValue = "") String dept, @RequestParam(defaultValue = "") String q) {
        auth.lotteryGuest(request);
        return lottery.find(scene, dept, q);
    }
    /** The page has no account to match against, so the guest always picks a listed person. */
    @PostMapping("/lottery/{scene}/sign") Map<String,Object> webSign(HttpServletRequest request, @PathVariable String scene, @RequestBody Map<String,Object> input) {
        return lottery.customerSign(scene, auth.lotteryGuest(request), text(input, "participantId", 1, 64));
    }
    @PostMapping("/lottery/{scene}/register") Map<String,Object> webRegister(HttpServletRequest request, @PathVariable String scene, @RequestBody Map<String,Object> input) {
        return lottery.register(scene, auth.lotteryGuest(request), input);
    }

    // ---------- Mini program ----------
    @GetMapping("/me/lottery/{scene}") Map<String,Object> mine(HttpServletRequest request, @PathVariable String scene) {
        return lottery.mine(scene, auth.customer(request));
    }
    @GetMapping("/me/lottery/{scene}/people") Map<String,Object> people(HttpServletRequest request, @PathVariable String scene,
            @RequestParam(defaultValue = "") String dept, @RequestParam(defaultValue = "") String q) {
        auth.customer(request);
        return lottery.find(scene, dept, q);
    }
    @PostMapping("/me/lottery/{scene}/sign") Map<String,Object> sign(HttpServletRequest request, @PathVariable String scene, @RequestBody Map<String,Object> input) {
        // The mini program now sends an empty payload. Keep accepting participantId for
        // old clients already in the field; the new flow resolves the participant server side.
        String participantId = input.containsKey("participantId") ? text(input, "participantId", 1, 64) : "";
        return lottery.customerSign(scene, auth.customer(request), participantId);
    }
    @PostMapping("/me/lottery/{scene}/register") Map<String,Object> register(HttpServletRequest request, @PathVariable String scene, @RequestBody Map<String,Object> input) {
        return lottery.register(scene, auth.customer(request), input);
    }
}

@RestController @RequestMapping("/api/admin/lottery/events")
class LotteryAdminApi {
    static final String PAGE = "pages/lottery/index";
    final AuthService auth; final LotteryService lottery; final WechatGateway wx;
    LotteryAdminApi(AuthService auth, LotteryService lottery, WechatGateway wx) { this.auth = auth; this.lottery = lottery; this.wx = wx; }

    @GetMapping @Permit("lottery:read") List<Map<String,Object>> list(HttpServletRequest r) { return lottery.events(auth.admin(r)); }
    @PostMapping @Permit("lottery:write") Map<String,Object> create(HttpServletRequest r, @RequestBody Map<String,Object> in) { return lottery.create(auth.admin(r), in); }
    @GetMapping("/{id}") @Permit("lottery:read") Map<String,Object> detail(HttpServletRequest r, @PathVariable String id) { return lottery.detail(auth.admin(r), id); }
    @GetMapping("/{id}/stage") @Permit("lottery:read") Map<String,Object> stage(HttpServletRequest r, @PathVariable String id) { return lottery.stage(auth.admin(r), id); }
    @PutMapping("/{id}") @Permit("lottery:write") Map<String,Object> save(HttpServletRequest r, @PathVariable String id, @RequestBody Map<String,Object> in) { return lottery.save(auth.admin(r), id, in); }
    @PostMapping("/{id}/import") @Permit("lottery:write") Map<String,Object> importData(HttpServletRequest r, @PathVariable String id, @RequestBody Map<String,Object> in) { return lottery.importData(auth.admin(r), id, in); }
    @PutMapping("/{id}/participants") @Permit("lottery:write") Map<String,Object> participant(HttpServletRequest r, @PathVariable String id, @RequestBody Map<String,Object> in) { return lottery.saveParticipant(auth.admin(r), id, in); }
    @PutMapping("/{id}/participants/{person}/sign") @Permit("lottery:write") Map<String,Object> sign(HttpServletRequest r, @PathVariable String id, @PathVariable String person, @RequestBody Map<String,Object> in) { return lottery.adminSign(auth.admin(r), id, person, LotteryService.flag(in, "signed")); }
    @PutMapping("/{id}/walkins/{walkin}") @Permit("lottery:write") Map<String,Object> walkin(HttpServletRequest r, @PathVariable String id, @PathVariable String walkin, @RequestBody Map<String,Object> in) { return lottery.resolveWalkin(auth.admin(r), id, walkin, text(in, "participantId", 0, 64)); }
    @PutMapping("/{id}/prizes") @Permit("lottery:write") Map<String,Object> prize(HttpServletRequest r, @PathVariable String id, @RequestBody Map<String,Object> in) { return lottery.savePrize(auth.admin(r), id, in); }
    @DeleteMapping("/{id}/prizes/{prize}") @Permit("lottery:write") Map<String,Object> deletePrize(HttpServletRequest r, @PathVariable String id, @PathVariable String prize) { return lottery.deletePrize(auth.admin(r), id, prize); }
    @PutMapping("/{id}/rules") @Permit("lottery:rules") Map<String,Object> rules(HttpServletRequest r, @PathVariable String id, @RequestBody Map<String,Object> in) { return lottery.saveRules(auth.admin(r), id, in); }
    @PostMapping("/{id}/simulate") @Permit("lottery:rules") Map<String,Object> simulate(HttpServletRequest r, @PathVariable String id, @RequestBody Map<String,Object> in) { return lottery.simulate(auth.admin(r), id, integer(in, "rounds", 200)); }
    @PostMapping("/{id}/draw") @Permit("lottery:write") Map<String,Object> draw(HttpServletRequest r, @PathVariable String id, @RequestBody Map<String,Object> in) { return lottery.draw(auth.admin(r), id, in); }
    @PostMapping("/{id}/winners/{win}/void") @Permit("lottery:write") Map<String,Object> voidWin(HttpServletRequest r, @PathVariable String id, @PathVariable String win) { return lottery.voidWin(auth.admin(r), id, win); }
    @PostMapping("/{id}/reset") @Permit("lottery:write") Map<String,Object> reset(HttpServletRequest r, @PathVariable String id, @RequestBody Map<String,Object> in) { return lottery.reset(auth.admin(r), id, in); }
    @GetMapping("/{id}/qrcode") @Permit("lottery:read") ResponseEntity<byte[]> qrcode(HttpServletRequest r, @PathVariable String id, @RequestParam(defaultValue = "release") String version) {
        LotteryService.allowed(auth.admin(r));
        if (!Set.of("release", "trial").contains(version)) throw error(400, "请选择正式版或体验版二维码。");
        byte[] image = wx.miniProgramCode(str(lottery.event(id, false), "scene"), PAGE, version);
        boolean png = image.length > 3 && image[0] == (byte)0x89 && image[1] == 'P';
        return ResponseEntity.ok().contentType(png ? MediaType.IMAGE_PNG : MediaType.IMAGE_JPEG)
            .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename("活动小程序码" + (png ? ".png" : ".jpg"), StandardCharsets.UTF_8).build().toString()).body(image);
    }
}
