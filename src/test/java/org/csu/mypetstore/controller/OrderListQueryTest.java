package org.csu.mypetstore.controller;

import org.csu.mypetstore.dto.OrderSummary;
import org.csu.mypetstore.service.OrderService;
import org.csu.mypetstore.session.LoginSession;
import org.csu.mypetstore.session.LoginUser;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 我的订单：五状态筛选、完整订单号精确匹配、非法参数 400。
 * 断言基于当前库里的真实数据推算，不写死种子订单号。
 */
@SpringBootTest
@AutoConfigureMockMvc
class OrderListQueryTest {

    private static final Long ALICE = 1L;

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private OrderService orderService;

    @Test
    void filtersByStatus() throws Exception {
        List<OrderSummary> all = orderService.listOrders(ALICE);
        String target = pickStatusWithData(all);

        long expected = all.stream().filter(o -> o.status().equals(target)).count();

        mockMvc.perform(get("/orders").param("status", target).session(aliceSession()))
               .andExpect(status().isOk())
               .andExpect(content().string(containsString("共 " + expected + " 单")));
    }

    @Test
    void searchesByExactOrderNo() throws Exception {
        List<OrderSummary> all = orderService.listOrders(ALICE);
        String orderNo = all.get(0).orderNo();

        mockMvc.perform(get("/orders").param("orderNo", orderNo).session(aliceSession()))
               .andExpect(status().isOk())
               .andExpect(content().string(containsString("共 1 单")))
               .andExpect(content().string(containsString(orderNo)));

        // 只匹配完整订单号，不做模糊查询
        mockMvc.perform(get("/orders").param("orderNo", orderNo.substring(0, orderNo.length() - 1))
                                      .session(aliceSession()))
               .andExpect(content().string(containsString("没有符合条件的订单")));
    }

    @Test
    void rejectsIllegalStatus() throws Exception {
        mockMvc.perform(get("/orders").param("status", "SHIPPING").session(aliceSession()))
               .andExpect(status().isBadRequest());
    }

    @Test
    void rejectsOverlongOrderNo() throws Exception {
        mockMvc.perform(get("/orders").param("orderNo", "A".repeat(41)).session(aliceSession()))
               .andExpect(status().isBadRequest());
    }

    @Test
    void respectsPageSize() throws Exception {
        mockMvc.perform(get("/orders").param("pageSize", "2").session(aliceSession()))
               .andExpect(status().isOk())
               .andExpect(content().string(containsString("class=\"orders\"")));
        mockMvc.perform(get("/orders").param("pageSize", "0").session(aliceSession()))
               .andExpect(status().isBadRequest());
    }

    private String pickStatusWithData(List<OrderSummary> all) {
        return all.get(0).status();
    }

    private MockHttpSession aliceSession() {
        MockHttpSession session = new MockHttpSession();
        session.setAttribute(LoginSession.KEY, new LoginUser(ALICE, "alice", "林同学", "CUSTOMER"));
        return session;
    }
}
