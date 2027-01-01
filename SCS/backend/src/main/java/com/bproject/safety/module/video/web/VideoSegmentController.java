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
 * 监控视频标准只读接口（SYS-E-12 / 规格书 5.5 / 8.2 / 第 26 次组会契约三）。
 *
 * <p>严格只读 GET：严禁任何云台/PTZ/变焦/设备控制接口（★1.3.1），严禁向浏览器返回摄像头明文账密。
 * 完整保留既有 {@code /api/v1/video/segments} 向后兼容，同时补齐契约三 4 个标准只读接口：</p>
 * <ul>
 *   <li>{@code GET /api/v1/video/cameras}（CAM_META 点位元数据与设备反查）</li>
 *   <li>{@code GET /api/v1/video/live-url}（CAM_LINK 实时流地址签发）</li>
 *   <li>{@code GET /api/v1/video/recordings}（VIDEO_CLIP 录像分段检索）</li>
 *   <li>{@code GET /api/v1/video/playback-url}（VIDEO_CLIP 历史回放流签发）</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1/video")
@Tag(name = "监控视频（只读 SYS-E-12）", description = "标准只读监控点位、实时流、历史录像检索与回放签发（★1.3.1 只监不控）")
public class VideoSegmentController {

    private final VideoSegmentService service;

    public VideoSegmentController(VideoSegmentService service) {
        this.service = service;
    }

    @GetMapping("/segments")
    @Operation(summary = "向后兼容：按设备编码/摄像头编号与时间窗查询关联监控片段（只读，异常降级为空列表）")
    public VideoSegmentService.VideoSegmentResult segments(
            @RequestParam(required = false) String systemCode,
            @RequestParam(required = false) String cameraCode,
            @RequestParam(required = false) String deviceCode,
            @RequestParam(required = false) String areaCode,
            @RequestParam(required = false) String startTime,
            @RequestParam(required = false) String endTime) {
        return service.query(VideoSegmentQuery.of(systemCode, cameraCode, deviceCode, areaCode, startTime, endTime));
    }

    @GetMapping("/cameras")
    @Operation(summary = "SYS-E-12 CAM_META：查询监控点位元数据（支持 areaCode / deviceCode 反查就近摄像头）")
    public VideoSegmentService.VideoCameraListResult cameras(
            @RequestParam(required = false) String systemCode,
            @RequestParam(required = false) String projectId,
            @RequestParam(required = false) String regionId,
            @RequestParam(required = false) String areaCode,
            @RequestParam(required = false) String deviceCode) {
        return service.listCameras(systemCode, projectId, regionId, areaCode, deviceCode);
    }

    @GetMapping("/live-url")
    @Operation(summary = "SYS-E-12 CAM_LINK：获取摄像头实时流地址（未绑流时诚实返回 playUrl=null, protocol=UNBOUND）")
    public VideoSegmentService.LiveStreamResult liveUrl(
            @RequestParam(required = false) String systemCode,
            @RequestParam(required = false) String cameraCode,
            @RequestParam(required = false) String profile,
            @RequestParam(required = false) String protocol,
            @RequestParam(required = false) String projectId,
            @RequestParam(required = false) String regionId) {
        return service.issueLiveUrl(systemCode, cameraCode, profile, protocol, projectId, regionId);
    }

    /** 向后兼容既有 4 参直接调用。 */
    public VideoSegmentService.LiveStreamResult liveUrl(
            String systemCode, String cameraCode, String profile, String protocol) {
        return liveUrl(systemCode, cameraCode, profile, protocol, null, null);
    }

    @GetMapping("/recordings")
    @Operation(summary = "SYS-E-12 VIDEO_CLIP：按摄像头编号与起止时间检索历史录像分段（只读）")
    public VideoSegmentService.VideoRecordingListResult recordings(
            @RequestParam(required = false) String systemCode,
            @RequestParam(required = false) String cameraCode,
            @RequestParam(required = false) String startTime,
            @RequestParam(required = false) String endTime,
            @RequestParam(required = false) String streamType,
            @RequestParam(required = false) String projectId,
            @RequestParam(required = false) String regionId) {
        return service.searchRecordings(systemCode, cameraCode, startTime, endTime, streamType, projectId, regionId);
    }

    /** 向后兼容既有 5 参直接调用。 */
    public VideoSegmentService.VideoRecordingListResult recordings(
            String systemCode, String cameraCode, String startTime, String endTime, String streamType) {
        return recordings(systemCode, cameraCode, startTime, endTime, streamType, null, null);
    }

    @GetMapping("/playback-url")
    @Operation(summary = "SYS-E-12 VIDEO_CLIP：签发历史录像回放流地址（支持 startTime/endTime/clipId 与 targetTime；未接流时诚实返回 status=RECORDING_GAP）")
    public VideoSegmentService.PlaybackUrlResult playbackUrl(
            @RequestParam(required = false) String systemCode,
            @RequestParam(required = false) String cameraCode,
            @RequestParam(required = false) String startTime,
            @RequestParam(required = false) String endTime,
            @RequestParam(required = false) String format,
            @RequestParam(required = false) String clipId,
            @RequestParam(required = false) String targetTime,
            @RequestParam(required = false) String projectId,
            @RequestParam(required = false) String regionId) {
        return service.issuePlaybackUrl(
                systemCode, cameraCode, startTime, endTime, format, clipId, targetTime, projectId, regionId);
    }

    /** 向后兼容既有 7 参直接调用。 */
    public VideoSegmentService.PlaybackUrlResult playbackUrl(
            String systemCode, String cameraCode, String startTime, String endTime,
            String format, String clipId, String targetTime) {
        return playbackUrl(systemCode, cameraCode, startTime, endTime, format, clipId, targetTime, null, null);
    }
}
