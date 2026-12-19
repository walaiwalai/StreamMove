package com.sh.engine.processor.uploader;

import com.sh.config.model.storage.FileStatusModel;
import com.sh.engine.model.ffmpeg.MediaCmd;
import com.sh.engine.constant.UploadPlatformEnum;
import com.sh.engine.service.NetDiskCopyService;
import java.lang.reflect.Field;
import static org.mockito.Mockito.*;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import javax.imageio.ImageIO;

import static org.junit.Assert.*;

/** 单视频上传器必须在网络和投稿副作用前拒绝不满足契约的请求。 */
public class SingleVideoPublicationTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    @Test public void multipleInputsCannotBeSilentlyReducedToTheFirstFile() throws Exception {
        File directory = temporary.newFolder();
        File first = new File(directory, "P01.mp4"), second = new File(directory, "P02.mp4");
        Files.write(first.toPath(), new byte[]{1});
        Files.write(second.toPath(), new byte[]{2});
        new FileStatusModel().writeSelfToFile(directory.toString());
        UploadRequest request = new UploadRequest(directory.toString(), Arrays.asList(first, second), null, null, "neutral");
        for (Uploader uploader : Arrays.asList(new DouyinWebUploader(), new WechatVideoWebUploader(), new MeituanWebUploader())) {
            try { uploader.upload(request); fail("multiple media must fail before publication"); }
            catch (IllegalArgumentException expected) { assertTrue(expected.getMessage().contains("exactly one")); }
            assertTrue(FileStatusModel.loadFromFile(directory.toString()).getFinishedPlatforms().isEmpty());
            assertTrue(FileStatusModel.loadFromFile(directory.toString()).getUploadInfo().isEmpty());
        }
    }

    @Test public void missingInputCannotBeReportedAsSuccessfulPublication() throws Exception {
        File directory = temporary.newFolder();
        File video = new File(directory, "highlight.mp4");
        Files.write(video.toPath(), new byte[]{1});
        UploadRequest request = new UploadRequest(directory.toString(), Collections.singletonList(video), null, null, "neutral");
        Files.delete(video.toPath());
        for (Uploader uploader : Arrays.asList(new DouyinWebUploader(), new WechatVideoWebUploader(), new MeituanWebUploader())) {
            try { uploader.upload(request); fail("lost input must not complete publication"); }
            catch (IllegalArgumentException expected) { assertTrue(expected.getMessage().contains("unavailable")); }
        }
    }

    @Test public void threePlatformsExtractReadableCoversInSeparateDirectories() throws Exception {
        File directory = temporary.newFolder("publication $HOME");
        File video = new File(directory, "highlight.v2.mp4");
        MediaCmd.command("ffmpeg", "-nostdin", "-v", "error",
                "-f", "lavfi", "-i", "color=c=blue:s=160x90:r=10", "-t", "2", "-c:v", "libx264", video.toString());
        for (Uploader uploader : Arrays.asList(new DouyinWebUploader(), new WechatVideoWebUploader(), new MeituanWebUploader())) {
            File cover = uploader.extractFirstFrameCover(directory.toString(), video);
            assertEquals(new File(directory, uploader.getType() + "-cover/highlight.v2#1.jpg"), cover);
            BufferedImage frame = ImageIO.read(cover);
            assertEquals(160, frame.getWidth());
            assertEquals(90, frame.getHeight());
            assertTrue(new Color(frame.getRGB(80, 45)).getBlue() > 200);
        }
    }

    @Test public void aSingleExplicitInputRemainsUsable() throws Exception {
        File video = temporary.newFile("highlight.mp4");
        Files.write(video.toPath(), new byte[]{1});
        UploadRequest request = new UploadRequest(video.getParent(), Collections.singletonList(video), null, null, "neutral");
        assertEquals(video, request.singleVideo());
    }

    @Test public void netDiskUsesTheSuppliedStreamerAndNeverStoresLocalPathsAsRemoteIds() throws Exception {
        File record = temporary.newFolder("opaque-batch", "2026-12-15-10-00-00");
        File clip = new File(record, "highlight.mp4");
        Files.write(clip.toPath(), new byte[]{1});
        new FileStatusModel().writeSelfToFile(record.toString());
        NetDiskCopyService disk = mock(NetDiskCopyService.class);
        Field service = AbstractNetDiskUploader.class.getDeclaredField("netDiskCopyService");
        service.setAccessible(true);
        QuarkPanUploader uploader = new QuarkPanUploader();
        service.set(uploader, disk);
        UploadRequest request = new UploadRequest(record.toString(), Collections.singletonList(clip), null, "zip", "neutral");
        when(disk.copyFileToNetDisk(UploadPlatformEnum.QUARK_PAN, clip, "neutral", "zip"))
                .thenThrow(new IllegalStateException("Rename failed")).thenReturn("highlight.zip");
        try {
            uploader.upload(request);
            fail("Failed rename accepted");
        } catch (IllegalStateException expected) {
            assertEquals("Rename failed", expected.getMessage());
        }
        assertTrue(FileStatusModel.loadFromFile(record.toString()).getUploadInfo().isEmpty());
        assertTrue(uploader.upload(request));
        assertTrue(uploader.upload(request));
        verify(disk, times(2)).copyFileToNetDisk(UploadPlatformEnum.QUARK_PAN, clip, "neutral", "zip");
        assertEquals("highlight.zip", FileStatusModel.loadFromFile(record.toString())
                .fetchRemoteVideoName("QUARK_PAN", clip.getName()));
    }
}
