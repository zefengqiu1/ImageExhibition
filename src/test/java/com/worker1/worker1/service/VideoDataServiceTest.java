package com.worker1.worker1.service;

import com.worker1.worker1.store.db.VideoDataRepository;
import com.worker1.worker1.store.model.VideoManageData;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.AdditionalAnswers.returnsFirstArg;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class VideoDataServiceTest {

    @Mock
    private VideoDataRepository videoDataRepository;

    @InjectMocks
    private VideoDataService videoDataService;

    @Test
    void createSavesPendingAuditAndDraftPublicationWhenStatusesAreMissing() {
        VideoManageData video = new VideoManageData();
        when(videoDataRepository.save(any(VideoManageData.class))).thenAnswer(returnsFirstArg());

        videoDataService.create(video);

        ArgumentCaptor<VideoManageData> savedVideo = ArgumentCaptor.forClass(VideoManageData.class);
        verify(videoDataRepository).save(savedVideo.capture());
        assertEquals(VideoManageData.AUDIT_PENDING, savedVideo.getValue().getAuditStatus());
        assertEquals(VideoManageData.PUBLISH_DRAFT, savedVideo.getValue().getPublishStatus());
    }
}
