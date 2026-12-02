package by.hack.mockbank;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Контракт A (CLAUDE.md 6) на данных из ../data. */
@SpringBootTest(properties = "mock.delay-seconds=0")
@AutoConfigureMockMvc
class BankApiTest {

    private static final String C = "/api/v1/clients/2000000020";

    @Autowired
    MockMvc mvc;
    @Autowired
    ObjectMapper mapper;

    @AfterEach
    void reset() throws Exception {
        mvc.perform(post("/admin/reset")).andExpect(status().isOk());
    }

    private static MockHttpServletRequestBuilder rid(MockHttpServletRequestBuilder b) {
        return b.header("X-Request-ID", UUID.randomUUID().toString());
    }

    private JsonNode json(MvcResult r) throws Exception {
        return mapper.readTree(r.getResponse().getContentAsByteArray());
    }

    @Test
    void requestIdIsRequired() throws Exception {
        mvc.perform(get(C)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.error").value("Bad Request"))
                .andExpect(jsonPath("$.path").value(C))
                .andExpect(jsonPath("$.timestamp").exists());
        mvc.perform(get(C).header("X-Request-ID", "abc")).andExpect(status().isBadRequest());
        String id = UUID.randomUUID().toString();
        mvc.perform(get(C).header("X-Request-ID", id)).andExpect(status().isOk()).andExpect(header().string("X-Request-ID", id));
    }

    @Test
    void clientAndNotFound() throws Exception {
        mvc.perform(rid(get(C))).andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(2000000020L))
                .andExpect(jsonPath("$.accounts.length()").value(2));
        mvc.perform(rid(get("/api/v1/clients/1"))).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.message").value("Клиент с id=1 не найден"));
    }

    @Test
    void counterpartiesFilters() throws Exception {
        mvc.perform(rid(get(C + "/counterparties"))).andExpect(jsonPath("$.length()").value(5))
                .andExpect(jsonPath("$[0].counterparty_id").exists());
        mvc.perform(rid(get(C + "/counterparties").param("name", "астра"))).andExpect(jsonPath("$.length()").value(1));
        mvc.perform(rid(get(C + "/counterparties").param("unp", "200000107"))).andExpect(jsonPath("$[0].name").value("ООО «АСТРА»"));
        mvc.perform(rid(get(C + "/counterparties").param("name", "нет такого"))).andExpect(jsonPath("$.length()").value(0));
        mvc.perform(rid(get(C + "/counterparties").param("unp", "12"))).andExpect(status().isBadRequest());
    }

    @Test
    void balance() throws Exception {
        mvc.perform(rid(get("/api/v1/accounts/BY02BPSB30121962750139330010/balance"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.balance").value("8750.40"))
                .andExpect(jsonPath("$.currency.code").value("933"));
        mvc.perform(rid(get("/api/v1/accounts/BY00XXXX/balance"))).andExpect(status().isBadRequest());
        mvc.perform(rid(get("/api/v1/accounts/BY13BPSB30120000000000000999/balance"))).andExpect(status().isNotFound());
    }

    @Test
    void documentsFiltersAndPaging() throws Exception {
        mvc.perform(rid(get(C + "/documents"))).andExpect(jsonPath("$.length()").value(12));
        mvc.perform(rid(get(C + "/documents").param("limit", "5").param("offset", "10"))).andExpect(jsonPath("$.length()").value(2));
        mvc.perform(rid(get(C + "/documents").param("dateFrom", "2026-11-01").param("dateTo", "2026-11-30")))
                .andExpect(jsonPath("$.length()").value(4));
        mvc.perform(rid(get(C + "/documents").param("statusId", "17050"))).andExpect(jsonPath("$.length()").value(1));
        mvc.perform(rid(get(C + "/documents").param("limit", "101"))).andExpect(status().isBadRequest());
        mvc.perform(rid(get(C + "/documents").param("dateFrom", "01.11.2026"))).andExpect(status().isBadRequest());
        mvc.perform(rid(get("/api/v1/clients/2000000032/documents"))).andExpect(jsonPath("$.length()").value(0));
    }

    @Test
    void documentLifecycleAndConflicts() throws Exception {
        MvcResult created = mvc.perform(rid(post(C + "/documents")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"docType\":\"PAYDOCBY\",\"serviceType\":\"MOBILE_CLIENT\",\"customerCreatorId\":30700047}"))
                .andExpect(status().isCreated()).andExpect(header().exists("Location")).andReturn();
        long id = json(created).get("id").asLong();
        String doc = C + "/documents/" + id;
        String sign = "{\"signerId\":30700047,\"signType\":\"GOS_ECP\",\"signature\":\"abc\",\"certificateSerial\":\"1\"}";

        // подписать черновик нельзя: сначала PATCH
        mvc.perform(rid(post(doc + "/sign")).contentType(MediaType.APPLICATION_JSON).content(sign)).andExpect(status().isConflict());

        mvc.perform(rid(patch(doc)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"isFavorite\":false,\"attributes\":[{\"enumName\":\"COMMON_COLUMNS_AMOUNT\",\"value\":\"10.00\"}]}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status.id").value(17010))
                .andExpect(jsonPath("$.attributes[0].value").value("10.00"));
        // слияние по enumName
        mvc.perform(rid(patch(doc)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"attributes\":[{\"enumName\":\"COMMON_COLUMNS_AMOUNT\",\"value\":\"20.00\"},{\"enumName\":\"PAYMENT_PURPOSE\",\"value\":\"x\"}]}"))
                .andExpect(jsonPath("$.attributes.length()").value(2)).andExpect(jsonPath("$.attributes[0].value").value("20.00"));

        mvc.perform(rid(post(doc + "/sign")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"signType\":\"GOS_ECP\",\"signature\":\"\",\"certificateSerial\":\"1\"}"))
                .andExpect(status().isUnprocessableEntity());
        mvc.perform(rid(post(doc + "/sign")).contentType(MediaType.APPLICATION_JSON).content(sign))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status.id").value(17020))
                .andExpect(jsonPath("$.status.name").value("Принят банком"));
        // после подписи: ни PATCH, ни повторная подпись
        mvc.perform(rid(patch(doc)).contentType(MediaType.APPLICATION_JSON).content("{\"attributes\":[]}")).andExpect(status().isConflict());
        mvc.perform(rid(post(doc + "/sign")).contentType(MediaType.APPLICATION_JSON).content(sign)).andExpect(status().isConflict());

        mvc.perform(rid(post(C + "/documents")).contentType(MediaType.APPLICATION_JSON).content("{\"docType\":\"X\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(rid(patch(C + "/documents/1")).contentType(MediaType.APPLICATION_JSON).content("{\"attributes\":[]}"))
                .andExpect(status().isNotFound());
    }

    @Test
    void faultsByHeaderAndAdmin() throws Exception {
        mvc.perform(rid(get(C + "/documents")).header("X-Mock-Fault", "500")).andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.status").value(500));
        mvc.perform(rid(get(C + "/documents")).header("X-Mock-Fault", "empty")).andExpect(jsonPath("$.length()").value(0));
        mvc.perform(rid(get(C + "/documents")).header("X-Mock-Fault", "delay")).andExpect(status().isOk());

        mvc.perform(post("/admin/faults").contentType(MediaType.APPLICATION_JSON).content("{\"endpoint\":\"balance\",\"mode\":\"500\"}"))
                .andExpect(jsonPath("$.balance").value("500"));
        mvc.perform(rid(get("/api/v1/accounts/BY02BPSB30121962750139330010/balance"))).andExpect(status().isInternalServerError());
        mvc.perform(get("/admin/faults")).andExpect(jsonPath("$.balance").value("500"));
        mvc.perform(post("/admin/faults").contentType(MediaType.APPLICATION_JSON).content("{\"endpoint\":\"balance\",\"mode\":\"off\"}"));
        mvc.perform(rid(get("/api/v1/accounts/BY02BPSB30121962750139330010/balance"))).andExpect(status().isOk());
        mvc.perform(post("/admin/faults").contentType(MediaType.APPLICATION_JSON).content("{\"endpoint\":\"nope\",\"mode\":\"500\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void resetDropsCreatedDocuments() throws Exception {
        mvc.perform(rid(post(C + "/documents")).contentType(MediaType.APPLICATION_JSON).content("{\"docType\":\"PAYDOCBY\"}"))
                .andExpect(status().isCreated());
        mvc.perform(rid(get(C + "/documents"))).andExpect(jsonPath("$.length()").value(13));
        mvc.perform(post("/admin/reset")).andExpect(status().isOk());
        mvc.perform(rid(get(C + "/documents"))).andExpect(jsonPath("$.length()").value(12));
    }

    @Test
    void ibanCheckDigits() {
        assertThat(by.hack.mockbank.api.BankControllerAccess.ibanValid("BY02BPSB30121962750139330010")).isFalse();
        assertThat(by.hack.mockbank.api.BankControllerAccess.ibanValid("BY69BPSB30121159460179330000")).isTrue();
    }
}
