package org.csu.mypetstore.service;

import org.csu.mypetstore.dto.CategoryNavigation;
import org.csu.mypetstore.entity.Category;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 分类导航的测试。
 * <p>
 * 这里故意打真库（@SpringBootTest）而不是用 Mockito：
 * 要验证的正是"排序 + 分组"这段查询与组装，Mock 掉 Mapper 就等于把被测对象替换成假的。
 * Mockito 的用法见 UserServiceTest。
 */
@SpringBootTest
class CategoryServiceTest {

@Autowired
private CategoryService categoryService;

@Test
void returnsFiveTopLevelNodes() {
    List<CategoryNavigation> nav = categoryService.getNavigation();
    
    assertThat(nav).hasSize(5);
    assertThat(nav).extracting(node -> node.category().getCode())
                   .containsExactly("DOGS", "CATS", "FISH", "BIRDS", "REPTILES");
}

@Test
void everyTopLevelHasChildren() {
    List<CategoryNavigation> nav = categoryService.getNavigation();
    
    // 种子是"每个一级两个二级"，但管理端可以再加；这里只要求至少有一个，且犬类必备宠物/用品
    assertThat(nav).allSatisfy(node -> assertThat(node.children()).isNotEmpty());
    assertThat(nav.get(0).children())
            .extracting(Category::getName)
            .contains("宠物", "用品");
}

@Test
void childrenBelongToTheirParent() {
    List<CategoryNavigation> nav = categoryService.getNavigation();
    
    assertThat(nav).allSatisfy(node -> assertThat(node.children())
                                               .allSatisfy(child -> assertThat(child.getParentId()).isEqualTo(node.category().getId())));
}

@Test
void resolvesAllSecondLevelIdsWhenNoCategoryGiven() {
    List<Long> resolved = categoryService.resolveProductCategoryIds(null, CategoryService.TYPE_ALL);
    
    assertThat(resolved).hasSizeGreaterThanOrEqualTo(10);
    assertThat(resolved).doesNotContainNull();
}

@Test
void resolvesTopLevelToBothChildren() {
    // 犬类下必须包含宠物(101)与用品(102)；管理端再加的二级也合法
    assertThat(categoryService.resolveProductCategoryIds(1L, CategoryService.TYPE_ALL))
            .contains(101L, 102L);
}

@Test
void resolvesTopLevelWithPetsType() {
    assertThat(categoryService.resolveProductCategoryIds(1L, CategoryService.TYPE_PETS))
            .containsExactly(101L);
}

@Test
void resolvesTopLevelWithSuppliesType() {
    assertThat(categoryService.resolveProductCategoryIds(1L, CategoryService.TYPE_SUPPLIES))
            .containsExactly(102L);
}

@Test
void resolvesSecondLevelToItself() {
    assertThat(categoryService.resolveProductCategoryIds(101L, CategoryService.TYPE_ALL))
            .containsExactly(101L);
}

@Test
void resolvesPetsTypeAcrossAllTopLevels() {
    List<Long> resolved = categoryService.resolveProductCategoryIds(null, CategoryService.TYPE_PETS);
    
    // 不写死条数：只要筛出来的每个都是 _PETS 后缀的二级分类
    assertThat(resolved).isNotEmpty();
    assertThat(resolved).allSatisfy(id -> assertThat(categoryService.findById(id).orElseThrow().getCode())
                                                  .endsWith("_PETS"));
}

@Test
void returnsEmptyForUnknownCategory() {
    assertThat(categoryService.resolveProductCategoryIds(999L, CategoryService.TYPE_ALL)).isEmpty();
}

@Test
void normalizesUnknownProductTypeToAll() {
    assertThat(CategoryService.normalizeProductType("whatever")).isEqualTo(CategoryService.TYPE_ALL);
    assertThat(CategoryService.normalizeProductType(null)).isEqualTo(CategoryService.TYPE_ALL);
    assertThat(CategoryService.normalizeProductType("pets")).isEqualTo(CategoryService.TYPE_PETS);
}

}
