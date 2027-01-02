package com.worker1.worker1.controller;

import com.worker1.ranking.shared.RankPeriod;
import com.worker1.worker1.service.VideoHotRankService;
import com.worker1.worker1.service.VideoHotRankService.RankResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

@RestController
@RequestMapping("/api/videos/rank")
@CrossOrigin("*")
@RequiredArgsConstructor
@Slf4j
@ConditionalOnProperty(name = "feature.redis.enabled", havingValue = "true", matchIfMissing = true)
public class HotRankController {
    private final VideoHotRankService ranks;

    @GetMapping("/{type:realtime|daily|weekly|monthly}")
    public RankResponse current(@PathVariable String type, @RequestParam(defaultValue = "10") int top,
                                @RequestParam(defaultValue = "all") String category) {
        return ranks.read(RankPeriod.valueOf(type.toUpperCase(Locale.ROOT)), null, top, category);
    }

    @GetMapping("/weekly/history")
    public RankResponse week(@RequestParam String week, @RequestParam(defaultValue = "10") int top,
                             @RequestParam(defaultValue = "all") String category) {
        return ranks.read(RankPeriod.WEEKLY, week, top, category);
    }

    @GetMapping("/monthly/history")
    public RankResponse month(@RequestParam String month, @RequestParam(defaultValue = "10") int top,
                              @RequestParam(defaultValue = "all") String category) {
        return ranks.read(RankPeriod.MONTHLY, month, top, category);
    }

    @GetMapping("/all")
    public Map<String, Object> all(@RequestParam(defaultValue = "10") int top,
                                   @RequestParam(defaultValue = "all") String category) {
        Map<String, Object> result = new LinkedHashMap<>();
        Map<String, Object> meta = new LinkedHashMap<>();
        result.put("success", true);
        // /all 逐个读取实时、日、周、月四种周期，每个周期有独立的截止时间和版本。
        // 同一周期内总榜与三个分类榜才共享一次发布，因此每个周期的元数据需要分开返回。
        for (RankPeriod period : RankPeriod.values()) {
            RankResponse rank = ranks.read(period, null, top, category);
            result.put(period.type(), rank.data());
            meta.put(period.type(), Map.of("asOf", rank.asOf(), "windowStart", rank.windowStart(),
                    "generatedAt", rank.generatedAt(), "version", rank.version(), "stale", rank.stale(),
                    "partial", rank.partial(), "coverageStart", rank.coverageStart()));
        }
        result.put("meta", meta);
        return result;
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<?> invalid(IllegalArgumentException e) {
        return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
    }

    @ExceptionHandler(RuntimeException.class)
    ResponseEntity<?> unavailable(RuntimeException e) {
        // 区分正在等首轮发布或历史恢复的请求与其他故障。不可用时返回 503，避免前端将故障渲染成零播放榜。
        boolean pending = e instanceof VideoHotRankService.Unavailable missing && missing.pending;
        if (!(e instanceof VideoHotRankService.Unavailable)) log.warn("排行榜读取失败", e);
        return ResponseEntity.status(503).header("Retry-After", "10").body(Map.of(
                "success", false, "pending", pending, "message", pending ? "榜单生成中" : "榜单暂不可用"));
    }
}
