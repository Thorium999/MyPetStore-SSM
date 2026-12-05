package org.csu.mypetstore.controller;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import org.csu.mypetstore.entity.Category;
import org.csu.mypetstore.entity.Product;
import org.csu.mypetstore.service.CategoryService;
import org.csu.mypetstore.service.ProductService;
import org.csu.mypetstore.support.ParamCheck;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Set;

/**
 * 商品相关页面控制器。每个方法只做三件事：调 Service、塞 Model、返回视图名。
 * 不写业务规则、不拼查询条件、不做金额计算。
 * 方法名按"页面的语义"起，与 URL 无关。
 */
@Controller
public class ProductController {

/**
 * 商品类型白名单（PRD 第 14 章）
 */
private static final Set<String> PRODUCT_TYPES =
        Set.of(CategoryService.TYPE_ALL, CategoryService.TYPE_PETS, CategoryService.TYPE_SUPPLIES);

/**
 * 排序白名单：值由服务端映射成固定 SQL，绝不接收任意字段名
 */
private static final Set<String> SORTS = Set.of(
        ProductService.SORT_DEFAULT, ProductService.SORT_PRICE_ASC,
        ProductService.SORT_PRICE_DESC, ProductService.SORT_NEWEST);

private final CategoryService categoryService;
private final ProductService productService;

public ProductController(CategoryService categoryService, ProductService productService) {
    this.categoryService = categoryService;
    this.productService = productService;
}

@GetMapping({"/", "/index"})
public String welcome() {
    return "index";
}

@GetMapping("/main")
public String homePage(Model model) {
    model.addAttribute("nav", categoryService.getNavigation());
    model.addAttribute("newArrivals", productService.getNewArrivals());
    model.addAttribute("featured", productService.getFeatured());
    return "Main";
}

@GetMapping("/category")
public String productList(@RequestParam(required = false) Long categoryId,
                          @RequestParam(required = false) String productType,
                          @RequestParam(required = false) String sort,
                          @RequestParam(required = false) String keyword,
                          @RequestParam(required = false) Long page,
                          @RequestParam(required = false) Long pageSize,
                          Model model) {
    // 参数先按 PRD 第 14 章校验：非法值一律 400，不做静默兜底
    String type = ParamCheck.whitelist(productType, CategoryService.TYPE_ALL, PRODUCT_TYPES,
                                       "商品类型只能是 ALL、PETS 或 SUPPLIES");
    String appliedSort = ParamCheck.whitelist(sort, ProductService.SORT_DEFAULT, SORTS,
                                              "排序只能是 DEFAULT、PRICE_ASC、PRICE_DESC 或 NEWEST");
    String appliedKeyword = ParamCheck.keyword(keyword);
    long currentPage = ParamCheck.page(page);
    long currentSize = ParamCheck.pageSize(pageSize, ProductService.DEFAULT_PAGE_SIZE);
    
    // 页面状态统一成「一级分类 + 类型」：从首页点二级进来（如 101）时，
    // 折算成 犬类 + 宠物，这样筛选按钮的选中态和 URL 都能对上。
    Category selected = null;
    if (categoryId != null) {
        selected = categoryService.findById(categoryId)
                                  .orElseThrow(() -> ParamCheck.notFound("该分类不存在或已不可用"));
    }
    
    Long activeTopId = null;
    List<Long> categoryIds;
    if (selected == null) {
        categoryIds = categoryService.resolveProductCategoryIds(null, type);
    }
    else if (selected.getParentId() == null) {
        activeTopId = selected.getId();
        categoryIds = categoryService.resolveProductCategoryIds(activeTopId, type);
    }
    else {
        // 从二级进入：范围就锁这个二级，不再按类型过滤。
        // 否则编码不符合后缀约定的分类（管理端新增的）会退化成"整类"甚至查不到商品。
        activeTopId = selected.getParentId();
        categoryIds = List.of(selected.getId());
        type = CategoryService.typeOf(selected);
    }
    
    Page<Product> result = productService.search(categoryIds, appliedSort, appliedKeyword,
                                                 currentPage, currentSize);
    
    model.addAttribute("nav", categoryService.getNavigation());
    model.addAttribute("page", result);
    model.addAttribute("activeTopId", activeTopId);
    // 标题展示"当前条件"：从二级进来就显示二级（带上它的一级），否则显示一级；
    // 没有任何分类参数时 selected 为 null，页面显示"全部商品"
    model.addAttribute("currentCategory", selected);
    model.addAttribute("parentCategoryName",
                       selected != null && selected.getParentId() != null
                       ? categoryService.findById(selected.getParentId()).map(Category::getName).orElse(null)
                       : null);
    model.addAttribute("productType", type);
    model.addAttribute("sort", appliedSort);
    model.addAttribute("keyword", appliedKeyword);
    model.addAttribute("pageSize", result.getSize());
    model.addAttribute("hasFilter", !appliedKeyword.isEmpty() || activeTopId != null
                                    || !CategoryService.TYPE_ALL.equals(type));
    // 页码超过末页：保留筛选，给回最后一页的入口
    model.addAttribute("beyondLastPage", result.getPages() > 0 && currentPage > result.getPages());
    return "Category";
}

@GetMapping("/product")
public String productDetail(@RequestParam Long id, Model model) {
    Product product = productService.findOnSaleById(id)
                                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "商品不存在或已下架"));
    
    Category category = categoryService.findById(product.getCategoryId()).orElse(null);
    Category parent = (category != null && category.getParentId() != null) ?
                      categoryService.findById(category.getParentId()).orElse(null) : null;
    
    int stock = product.getStock() == null ? 0 : product.getStock();
    
    model.addAttribute("product", product);
    model.addAttribute("images", productService.getImages(product.getId()));
    model.addAttribute("category", category);
    model.addAttribute("parentCategory", parent);
    model.addAttribute("soldOut", stock == 0);
    // 至少留 1 个选项：售罄时下拉被禁用，但不会出现空 select
    model.addAttribute("maxQuantity", Math.max(1, Math.min(stock, ProductService.MAX_QUANTITY)));
    return "Product";
}

}
