package com.bproject.safety.module.video.web;

import com.bproject.safety.module.video.VideoSegmentQuery;
import com.bproject.safety.module.video.VideoSegmentService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 关联监控片段只读查询接口（规格书 5.5 / 8.2 / 议题四）。
 *
 * <p>统一公共视频函数入参：系统码 + 摄像头编号 + 起止时间段（可选设备编码 / 区域编码）。
 * 仅提供查询，不下发任何控制指令（★1.3.1）；台账不可用时优雅降级为空列表 + warnings。</p>
 */
@RestController
@RequestMapping("/api/v1/video")
@Tag(name = "视频片段", description = "关联监控片段只读查询（公共视频函数入参对齐）")
public class VideoSegmentController {

    private final VideoSegmentService service;

    public VideoSegmentController(VideoSegmentService service) {
        this.service = service;
    }

    @GetMapping("/segments")
    @Operation(summary = "按设备编码/摄像头编号与时间窗查询关联监控片段（只读，异常降级为空列表）")
    public VideoSegmentService.VideoSegmentResult segments(
            @RequestParam(required = false) String systemCode,
            @RequestParam(required = false) String cameraCode,
            @RequestParam(required = false) String deviceCode,
            @RequestParam(required = false) String areaCode,
            @RequestParam(required = false) String startTime,
            @RequestParam(required = false) String endTime) {
        return service.query(VideoSegmentQuery.of(systemCode, cameraCode, deviceCode, areaCode, startTime, endTime));
    }
}
