# 验收证据（AC-01 ~ AC-34）

对应 PRD 第 11 章「验收标准与需求追踪」。`run_ac.py` 会自动跑一遍场景并生成
`验收记录-AC.md`，断言直接查数据库，不只看页面文案。

## 前置条件

1. MySQL 已启动，库 `MyPetStore` 可访问；
2. **用户端**在 8080、**管理端**在 8081 运行中；
3. Python 3.8+（只用标准库，不需要 `pip install`）。

## 运行

```bash
python ac/run_ac.py                  # 全部场景，重新生成报告
python ac/run_ac.py AC-13 AC-20      # 只跑指定场景
python ac/run_ac.py --no-reset       # 不重置数据库（默认每个场景前重置成种子数据）
```

默认按种子数据重置，**会清掉当前库里的数据**，跑之前确认没有要保留的东西。

可用环境变量覆盖默认值：

| 变量 | 默认值 |
|---|---|
| `USER_BASE` | `http://localhost:8080` |
| `ADMIN_BASE` | `http://localhost:8081` |
| `MYSQL_BIN` | `C:\Program Files\MySQL\MySQL Server 8.4\bin\mysql.exe` |
| `MYSQL_USER` / `MYSQL_PASSWORD` | `root` / `PetStore123!` |

## 覆盖情况

脚本覆盖 33 个场景（AC-01 ~ AC-31、AC-33、AC-34）。**AC-32（按说明初始化并同时启动两端）
属于环境类证据，脚本无法自证**，需要人工截图：

- 两端启动日志（`Started ... in x seconds`）；
- 初始化前后 `SELECT` 的行数（用户 4 / 分类 15 / 商品 60 / 图片 100 / 购物车 10 / 订单 10 / 明细 20）；
- 两端各自的访问地址与管理端账号 `admin`。

## 两个场景用触发器制造故障

AC-16（下单中途异常）与 AC-23（取消中途异常）不改业务代码，而是在 MySQL 里临时建一个
`SIGNAL SQLSTATE '45000'` 的触发器，让写入必然失败，跑完立即 `DROP TRIGGER`。
这样验证的是真实的 `@Transactional` 回滚，而不是一句文案。
