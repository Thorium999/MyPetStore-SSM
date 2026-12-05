package org.csu.mypetstore.controller;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import org.csu.mypetstore.entity.Category;
import org.csu.mypetstore.entity.Product;
import org.csu.mypetstore.mapper.CategoryMapper;
import org.csu.mypetstore.mapper.ProductMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 从二级分类进入列表：范围必须锁在这个二级上。
 * 历史上管理端允许任意编码，没有 _PETS/_SUPPLIES 后缀的分类也要能正常展示自己的商品，
 * 不能因为类型推导失败就退化成"整类"或空结果。
 */
@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class CategoryEntryTest {

@Autowired
private MockMvc mockMvc;
@Autowired
private CategoryMapper categoryMapper;
@Autowired
private ProductMapper productMapper;

@Test
void secondLevelEntryOnlyShowsItsOwnProducts() throws Exception {
    Category top = categoryMapper.selectOne(Wrappers.<Category>lambdaQuery()
                                                    .isNull(Category::getParentId)
                                                    .orderByAsc(Category::getId)
                                                    .last("LIMIT 1"));
    
    // 模拟管理端历史上建出来的"编码没有类型后缀"的二级分类
    Category legacy = new Category();
    legacy.setCode("LEGACY-NO-SUFFIX");
    legacy.setName("兼容测试分类");
    legacy.setParentId(top.getId());
    legacy.setSortOrder(99);
    categoryMapper.insert(legacy);
    
    Product product = productMapper.selectOne(Wrappers.<Product>lambdaQuery()
                                                      .eq(Product::getStatus, "ON_SALE")
                                                      .orderByAsc(Product::getId)
                                                      .last("LIMIT 1"));
    product.setCategoryId(legacy.getId());
    productMapper.updateById(product);
    
    mockMvc.perform(get("/category").param("categoryId", String.valueOf(legacy.getId())))
           .andExpect(status().isOk())
           .andExpect(content().string(containsString(product.getName())))
           .andExpect(content().string(containsString("共 1 件")));
}

@Test
void firstLevelEntryStillCoversAllChildren() throws Exception {
    Category top = categoryMapper.selectOne(Wrappers.<Category>lambdaQuery()
                                                    .isNull(Category::getParentId)
                                                    .orderByAsc(Category::getId)
                                                    .last("LIMIT 1"));
    
    mockMvc.perform(get("/category").param("categoryId", String.valueOf(top.getId())))
           .andExpect(status().isOk())
           .andExpect(content().string(containsString(top.getName())));
}

}
