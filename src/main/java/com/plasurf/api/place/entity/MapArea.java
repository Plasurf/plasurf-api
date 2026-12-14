package com.plasurf.api.place.entity;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import java.math.BigDecimal;

/**
 * 지도 경계와 거리의 기준점.
 * 근거: plasurf-docs design/api/places-and-records.md "지도 안의 장소 조회", design/api/openapi/member/places.yaml listMapPlaces
 *
 * 중심이 없는 조회(지도 하이라이트)는 중심에 null을 넘기고 경계만 쓴다.
 * 날짜 변경선을 넘는 영역은 없다(west가 east보다 크면 400).
 * 값이 double인 이유: places의 위도와 경도가 double precision이다. 저장할 때 이미 반올림된 좌표라 그보다 작은 차이(37도에서 약 7e-15도)는
 * 조회에서 구분할 수 없다. numeric으로 비교하면 좌표 인덱스도 쓰지 못한다.
 */
public record MapArea(double south, double west, double north, double east, double centerLatitude, double centerLongitude) {

    private static final BigDecimal MAX_LATITUDE = BigDecimal.valueOf(90);
    private static final BigDecimal MAX_LONGITUDE = BigDecimal.valueOf(180);

    /**
     * 쿼리 원문을 검사한다. 중심은 두 값을 함께 보내거나 함께 생략하며, 생략하면 경계의 가운데다. 중심은 경계 밖이어도 된다.
     *
     * @throws ApiException 400 VALIDATION_FAILED: 경계가 없거나 뒤집혔다, 값이 숫자가 아니거나 범위 밖이다, 중심을 하나만 보냈다
     */
    public static MapArea parse(String south, String west, String north, String east, String centerLatitude, String centerLongitude) {
        BigDecimal southValue = number(south, MAX_LATITUDE);
        BigDecimal westValue = number(west, MAX_LONGITUDE);
        BigDecimal northValue = number(north, MAX_LATITUDE);
        BigDecimal eastValue = number(east, MAX_LONGITUDE);
        // double로 바꾸기 전에 비교한다. 바꾼 뒤에는 37.0000000000000001과 37이 같아져 뒤집힌 경계가 통과했다(PR #87 리뷰).
        if (southValue.compareTo(northValue) > 0 || westValue.compareTo(eastValue) > 0 || (centerLatitude == null) != (centerLongitude == null)) {
            throw invalid();
        }
        return new MapArea(southValue.doubleValue(), westValue.doubleValue(), northValue.doubleValue(), eastValue.doubleValue(),
                centerOf(centerLatitude, southValue, northValue, MAX_LATITUDE),
                centerOf(centerLongitude, westValue, eastValue, MAX_LONGITUDE));
    }

    private static double centerOf(String raw, BigDecimal low, BigDecimal high, BigDecimal max) {
        return raw == null ? (low.doubleValue() + high.doubleValue()) / 2 : number(raw, max).doubleValue();
    }

    /** BigDecimal로 읽는 이유: Double.parseDouble은 NaN, Infinity, 16진수, 접미사(1d)도 받는다. */
    private static BigDecimal number(String raw, BigDecimal max) {
        if (raw == null) {
            throw invalid();
        }
        BigDecimal value;
        try {
            value = new BigDecimal(raw);
        } catch (NumberFormatException e) {
            throw invalid();
        }
        if (value.abs().compareTo(max) > 0) {
            throw invalid();
        }
        return value;
    }

    private static ApiException invalid() {
        return new ApiException(ErrorCode.VALIDATION_FAILED);
    }
}
