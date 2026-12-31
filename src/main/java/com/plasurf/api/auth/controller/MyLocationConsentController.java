package com.plasurf.api.auth.controller;

import com.plasurf.api.auth.dto.LocationConsentRequest;
import com.plasurf.api.auth.dto.LocationConsentResponse;
import com.plasurf.api.auth.service.MyLocationConsentService;
import com.plasurf.api.common.web.ApiPaths;
import com.plasurf.api.common.web.CacheHeaders;
import com.plasurf.api.common.web.MemberPrincipal;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** 근거: plasurf-docs design/api/openapi/member/location-consent.yaml, design/api/authentication.md "현재 위치 이용 동의" */
@RestController
@RequiredArgsConstructor
public class MyLocationConsentController {

    private static final String PATH = ApiPaths.V1 + "/me/location-consent";

    private final MyLocationConsentService myLocationConsentService;

    @GetMapping(PATH)
    ResponseEntity<LocationConsentResponse> find(MemberPrincipal member) {
        return ok(myLocationConsentService.find(member.accountId()));
    }

    @PutMapping(PATH)
    ResponseEntity<LocationConsentResponse> accept(MemberPrincipal member, @Valid @RequestBody LocationConsentRequest request) {
        return ok(myLocationConsentService.accept(member, request.version()));
    }

    @DeleteMapping(PATH)
    ResponseEntity<Void> withdraw(MemberPrincipal member) {
        myLocationConsentService.withdraw(member);
        return ResponseEntity.noContent()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .build();
    }

    private static ResponseEntity<LocationConsentResponse> ok(LocationConsentResponse body) {
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .body(body);
    }
}
