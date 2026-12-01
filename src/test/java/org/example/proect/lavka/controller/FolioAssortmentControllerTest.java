package org.example.proect.lavka.controller;

import org.example.proect.lavka.dao.folio.FolioAssortmentSupplementDao;
import org.example.proect.lavka.property.LavkaApiProperties;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class FolioAssortmentControllerTest {
    @Test void readOnlySupplementRequiresTokenAndBoundedPaintUaScope() {
        var dao = mock(FolioAssortmentSupplementDao.class);
        var props = new LavkaApiProperties();
        var controller = new FolioAssortmentController(dao, props);
        var from = LocalDate.of(2026,1,1);
        var through = from.plusDays(89);
        var request = new FolioAssortmentController.Request("Paint_Ua",from,through,List.of(7,1,7));
        assertEquals(503,controller.read(request,null).getStatusCode().value());
        props.setToken("fixture");
        assertEquals(401,controller.read(request,"other").getStatusCode().value());
        assertEquals(400,controller.read(new FolioAssortmentController.Request("Paint_Rus",from,through,List.of(1)),"fixture").getStatusCode().value());
        assertEquals(400,controller.read(new FolioAssortmentController.Request("Paint_Ua",from,from.plusDays(365),List.of(1)),"fixture").getStatusCode().value());
        verifyNoInteractions(dao);
        var response=controller.read(request,"fixture");
        assertNotNull(response.getBody());
        assertEquals(1,response.getBody().turnoverVersion());
        assertEquals(List.of(1,7),response.getBody().publishedWarehouses());
        verify(dao).read(from,through,List.of(1,7));
    }
}
