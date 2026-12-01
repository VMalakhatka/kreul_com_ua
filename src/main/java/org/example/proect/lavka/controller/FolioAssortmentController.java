package org.example.proect.lavka.controller;

import org.example.proect.lavka.dao.folio.FolioAssortmentSupplementDao;
import org.example.proect.lavka.property.LavkaApiProperties;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;

/** Private WordPress backend call. Counterparty keys never go to the storefront. */
@RestController
@RequestMapping("/admin/folio/assortment")
public class FolioAssortmentController {
    private final FolioAssortmentSupplementDao dao;
    private final LavkaApiProperties properties;
    public FolioAssortmentController(FolioAssortmentSupplementDao dao, LavkaApiProperties properties) {
        this.dao = dao;
        this.properties = properties;
    }

    public record Request(String sourceDatabase, LocalDate from, LocalDate through, List<Integer> publishedWarehouses) {}
    public record Response(String sourceDatabase, LocalDate from, LocalDate through, List<Integer> publishedWarehouses,
                           int turnoverVersion, List<FolioAssortmentSupplementDao.Row> rows) {}

    @PostMapping("/supplement")
    public ResponseEntity<Response> read(@RequestBody Request request,
            @RequestHeader(value="X-Auth-Token",required=false) String token) {
        String expected=properties.getToken();
        if (expected==null || expected.isBlank()) return ResponseEntity.status(503).build();
        if (token==null || !MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),token.getBytes(StandardCharsets.UTF_8))) return ResponseEntity.status(401).build();
        if (request==null || !"Paint_Ua".equals(request.sourceDatabase()) || request.from()==null || request.through()==null
                || request.through().isBefore(request.from()) || ChronoUnit.DAYS.between(request.from(),request.through())>=365
                || request.publishedWarehouses()==null || request.publishedWarehouses().isEmpty() || request.publishedWarehouses().size()>128
                || request.publishedWarehouses().stream().anyMatch(id -> id==null || id<1)) return ResponseEntity.badRequest().build();
        var published=request.publishedWarehouses().stream().distinct().sorted().toList();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new Response("Paint_Ua",request.from(),request.through(),published,1,
                dao.read(request.from(),request.through(),published)));
    }
}
