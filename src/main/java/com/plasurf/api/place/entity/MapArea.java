package com.plasurf.api.place.entity;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import java.math.BigDecimal;

/**
 * 지도 경계와 거리의 기준점.
 * 근거: plasurf-docs design/api/places-and-records.md "지도 안의 장소 조회", design/api/openapi/member/places.yaml listMapPlaces
 *
 * 날짜 변경선을 넘는 영역은 없다(west가 east보다 크면 400).
 */
public record MapArea(double south, double west, double north, double east, double centerLatitude, double centerLongitude) {

    private static final double MAX_LATITUDE = 90;
    private static final double MAX_LONGITUDE = 180;

    /**
     * 쿼리 원문을 검사한다. 중심은 두 값을 함께 보내거나 함께 생략하며, 생략하면 경계의 가운데다. 중심은 경계 밖이어도 된다(문서에
     * 제한이 없다).
     *
     * @throws ApiException 400 VALIDATION_FAILED: 경계가 없거나 뒤집혔다, 값이 숫자가 아니거나 범위 밖이다, 중심을 하나만 보냈다
     */
    public static MapArea parse(String south, String west, String north, String east, String centerLatitude, String centerLongitude) {
        double southValue = number(south, MAX_LATITUDE);
        double westValue = number(west, MAX_LONGITUDE);
        double northValue = number(north, MAX_LATITUDE);
        double eastValue = number(east, MAX_LONGITUDE);
        if (southValue > northValue || westValue > eastValue || (centerLatitude == null) != (centerLongitude == null)) {
            throw invalid();
        }
        return new MapArea(southValue, westValue, northValue, eastValue,
                centerLatitude == null ? (southValue + northValue) / 2 : number(centerLatitude, MAX_LATITUDE),
                centerLongitude == null ? (westValue + eastValue) / 2 : number(centerLongitude, MAX_LONGITUDE));
    }

    /** BigDecimal로 읽는 이유: Double.parseDouble은 NaN, Infinity, 16진수, 접미사(1d)도 받는다. */
    private static double number(String raw, double max) {
        if (raw == null) {
            throw invalid();
        }
        BigDecimal value;
        try {
            value = new BigDecimal(raw);
        } catch (NumberFormatException e) {
            throw invalid();
        }
        if (value.abs().compareTo(BigDecimal.valueOf(max)) > 0) {
            throw invalid();
        }
        return value.doubleValue();
    }

    private static ApiException invalid() {
        return new ApiException(ErrorCode.VALIDATION_FAILED);
    }
}
