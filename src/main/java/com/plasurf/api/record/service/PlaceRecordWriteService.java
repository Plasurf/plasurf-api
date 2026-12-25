package com.plasurf.api.record.service;

import com.plasurf.api.common.web.MemberLocks;
import com.plasurf.api.common.web.MemberPrincipal;
import com.plasurf.api.common.web.MemberPrincipalResolver;
import com.plasurf.api.media.service.MediaAttachmentService;
import com.plasurf.api.place.service.PlaceDetailPartsService;
import com.plasurf.api.profile.repository.DeletedTargetRestrictionRepository;
import com.plasurf.api.profile.repository.VisibleProfileSql;
import com.plasurf.api.record.dto.PlaceRecordView;
import com.plasurf.api.record.entity.PlaceRecordState;
import com.plasurf.api.record.entity.RecordPatch;
import com.plasurf.api.record.repository.PlaceRecordRepository;
import com.plasurf.api.record.repository.PlaceRecordRepository.LockedPlaceRecord;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 내 장소 기록 변경. 근거: plasurf-docs design/api/places-and-records.md "내 장소 기록 변경", "변경 요청 필드", "리뷰 쓰기·수정·삭제",
 *       design/data-model.md profile_places, profile_place_photos, media
 */
@Service
@RequiredArgsConstructor
public class PlaceRecordWriteService {

    private final PlaceDetailPartsService placeDetailPartsService;
    private final PlaceRecordRepository placeRecordRepository;
    private final MediaAttachmentService mediaAttachmentService;
    private final MyPlaceRecordService myPlaceRecordService;
    private final MemberLocks memberLocks;
    private final MemberPrincipalResolver memberPrincipalResolver;
    private final DeletedTargetRestrictionRepository restrictionRepository;
    private final Clock clock;

    /**
     * 검사 순서(본문 400은 컨트롤러가 마쳤다): 장소(404) → 기록을 잠그고 리뷰 버전(409 REVIEW_CHANGED) → 변경 후 상태(400 REVIEW_EMPTY,
     * 아이콘 조건) → 이미지(400, 409 MEDIA_NOT_READY). 처음 어긋난 것을 반환한다.
     * 한 트랜잭션이라 어느 단계에서 실패해도 함께 보낸 저장, 메모, 방문 상태, 공개 범위와 처음 만든 기록 행까지 반영하지 않는다.
     *
     * 잠금 순서: 리뷰를 바꾸는 요청은 계정 행 → 이 장소 기록 행 → 관련 이미지 행(ID 오름차순)이다. 계정 행을 먼저 잠그는 이유는 계정 파기의
     * 잠금 순서와 맞추기 위해서다(data-model media, docs PR 25). 리뷰를 건드리지 않는 요청은 이미지를 바꾸지 않아 계정 행을 잠그지 않는다.
     * 기록 행을 만들기 전에 프로필 행을 FOR KEY SHARE로 잡는다(MemberLocks.holdProfile).
     *
     * 계정과 프로필은 인증 계층과 같은 규칙으로 두 번 다시 확인한다(PR #66 1차, 2차 리뷰).
     * - 기록 행 INSERT 전: 프로필 행이 사라졌거나 쓸 수 없으면 FK 오류(500) 대신 인증 계층과 같은 오류로 끝난다.
     * - 기록 행을 잠근 뒤: 리뷰 외 변경은 계정을 잠그지 않아, 기록 잠금을 기다리는 사이 탈퇴 처리가 시작됐을 수 있다.
     * 오류는 401 SESSION_UNAVAILABLE(계정), 409 PROFILE_UNAVAILABLE(프로필 상태), 401 AUTHENTICATION_REQUIRED(프로필 행 없음)다.
     *
     * 시각: 기록 행을 새로 만들 때의 작성 시각은 요청을 받은 시각이고, 변경 시각(기록 수정 시각, 저장 시각, 리뷰 시각, 이미지 정리 시각)은
     * 기록 행 잠금을 얻은 뒤 읽는다. 먼저 읽은 시각으로 나중에 쓰면 먼저 커밋한 더 최근의 수정 시각을 과거 값으로 덮어써 목록 정렬이 거꾸로 간다
     * (PR #66 2차 리뷰).
     * 같은 장소 기록을 잠근 뒤 버전을 확인하므로, 같은 버전을 본 두 수정 중 먼저 커밋한 것만 성공하고 나중 것은 바뀐 버전을 보고 409다.
     *
     * 사진 연결에서 빠진 이미지는 연결 행을 바꾼 뒤 프로필 사진, 리뷰, 게시글 어디에도 연결이 없으면 DELETING으로 바꾸고 파일 삭제 작업을 등록한다.
     * 실제로 바뀐 값이 없으면 기록 수정 시각(목록 정렬 기준)을 올리지 않는다.
     * 대표 리뷰를 지우면 그 리뷰의 진행 중인 노출 제한을 같은 트랜잭션에서 종료한다. 고치면 리뷰 ID가 같아 제한이 유지된다.
     *
     * @return 반영 뒤 현재 프로필의 전체 기록
     * @throws com.plasurf.api.common.error.ApiException 404 NOT_FOUND, 401 SESSION_UNAVAILABLE, 409 PROFILE_UNAVAILABLE, 409 REVIEW_CHANGED, 400 REVIEW_EMPTY, 400 VALIDATION_FAILED,
     *         409 MEDIA_NOT_READY
     */
    @Transactional
    public PlaceRecordView patch(MemberPrincipal member, UUID placeId, RecordPatch patch) {
        UUID profileId = member.profileId();
        // 장소 행은 잠그지 않는다. 장소 행은 물리적으로 지우지 않아 이 확인과 기록 행 INSERT 사이에 사라지지 않는다.
        // 근거: plasurf-docs design/data-model.md "places"(폐업만으로 장소와 연결 기록을 삭제하지 않고 자동으로 병합하지 않는다),
        //       design/api/admin.md "공용 장소 등록", "공용 장소 수정"(장소 API는 등록과 수정뿐이다).
        // 주의: 장소 삭제나 병합이 생기면 여기서 장소 행을 잠가야 한다(FOR KEY SHARE). 그러지 않으면 INSERT가 FK 오류(500)로 끝난다.
        placeDetailPartsService.requireExists(placeId);
        if (patch.review() != null) {
            memberLocks.lockAccount(member.accountId());
        }
        memberLocks.holdProfile(profileId);
        memberPrincipalResolver.recheck(member);
        LockedPlaceRecord locked = placeRecordRepository.lock(profileId, placeId, clock.instant());
        memberPrincipalResolver.recheck(member);
        Instant now = clock.instant();
        PlaceRecordState current = locked.state();
        if (patch.review() != null) {
            current.requireReview(patch.review().expected());
        }
        PlaceRecordState next = current.apply(patch, now, placeRecordRepository::newReviewId);
        boolean photosChanged = current.photosChangedBy(next);
        List<UUID> nextPhotos = next.review() == null ? List.of() : next.review().photoIds();
        List<UUID> removed = current.photosRemovedBy(next);
        if (photosChanged) {
            mediaAttachmentService.lockForRelink(profileId, nextPhotos, removed);
        }
        if (!next.equals(current)) {
            placeRecordRepository.save(locked.rowId(), next, now);
            if (current.review() != null && next.review() == null) {
                restrictionRepository.end(VisibleProfileSql.Target.REPRESENTATIVE_REVIEW, current.review().id());
            }
        }
        if (photosChanged) {
            placeRecordRepository.replacePhotos(locked.rowId(), nextPhotos);
            mediaAttachmentService.releaseUnreferenced(removed, now);
        }
        return myPlaceRecordService.findView(profileId, placeId)
                .orElseThrow(() -> new IllegalStateException("같은 트랜잭션에서 잠근 기록을 찾지 못했다"));
    }
}
