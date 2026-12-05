package org.csu.mypetstore.controller;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 列表参数校验（PRD 第 14 章）：非法值 400、不存在分类 404、越界页给返回入口。
 */
@SpringBootTest
@AutoConfigureMockMvc
class ListQueryParamTest {

    @Autowired
    private MockMvc mockMvc;

    @Test
    void rejectsIllegalPageSize() throws Exception {
        mockMvc.perform(get("/category").param("pageSize", "0")).andExpect(status().isBadRequest());
        mockMvc.perform(get("/category").param("pageSize", "51")).andExpect(status().isBadRequest());
        mockMvc.perform(get("/category").param("pageSize", "abc")).andExpect(status().isBadRequest());
    }

    @Test
    void rejectsIllegalSortAndType() throws Exception {
        mockMvc.perform(get("/category").param("sort", "PRICE_HACK")).andExpect(status().isBadRequest());
        mockMvc.perform(get("/category").param("productType", "OTHER")).andExpect(status().isBadRequest());
    }

    @Test
    void rejectsOverlongKeyword() throws Exception {
        mockMvc.perform(get("/category").param("keyword", "a".repeat(121)))
               .andExpect(status().isBadRequest());
    }

    @Test
    void normalizesPageBelowOne() throws Exception {
        mockMvc.perform(get("/category").param("page", "0"))
               .andExpect(status().isOk())
               .andExpect(content().string(containsString("共 ")));
    }

    @Test
    void unknownCategoryIsNotFound() throws Exception {
        mockMvc.perform(get("/category").param("categoryId", "999999"))
               .andExpect(status().isNotFound());
    }

    @Test
    void pageSizeIsRespected() throws Exception {
        mockMvc.perform(get("/category").param("pageSize", "2"))
               .andExpect(status().isOk())
               .andExpect(content().string(containsString("class=\"shelf shelf--three\"")));
    }

    @Test
    void beyondLastPageShowsWayBack() throws Exception {
        mockMvc.perform(get("/category").param("page", "9999"))
               .andExpect(status().isOk())
               .andExpect(content().string(containsString("超出了范围")))
               .andExpect(content().string(containsString("回到第")));
    }
}
