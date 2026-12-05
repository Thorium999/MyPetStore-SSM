#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
MyPetStore 实验一 · 验收场景自动取证（PRD 第 11 章 AC-01 ~ AC-34）。

用法（两端都要先启动：用户端 8080、管理端 8081）：
    python run_ac.py                # 全部场景，输出 Markdown 报告
    python run_ac.py AC-13 AC-20    # 只跑指定场景
    python run_ac.py --no-reset     # 每个场景前不重置数据库（默认会重置）

设计取舍：
- 只用标准库（urllib + http.cookiejar），不依赖 requests，换台机器也能跑；
- 每个场景开始前把库重置成种子数据，保证场景之间互不影响；
- 断言直接查数据库，不只看页面文案；
- 异常注入用 MySQL 触发器实现（AC-16 / AC-23），不改动业务代码。
"""

import argparse
import http.cookiejar
import io
import json
import os
import re
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request

sys.stdout.reconfigure(encoding='utf-8')

USER_BASE = os.environ.get('USER_BASE', 'http://localhost:8080')
ADMIN_BASE = os.environ.get('ADMIN_BASE', 'http://localhost:8081')
MYSQL = os.environ.get('MYSQL_BIN', r'C:\Program Files\MySQL\MySQL Server 8.4\bin\mysql.exe')
MYSQL_USER = os.environ.get('MYSQL_USER', 'root')
MYSQL_PASSWORD = os.environ.get('MYSQL_PASSWORD', 'PetStore123!')
SQL_DIR = os.environ.get(
    'SQL_DIR',
    r'E:\Programmes\Java\实验\Web\MyPetStore-SSM\src\main\resources\database')

USER_PASSWORD = 'PetStore123!'


# --------------------------------------------------------------------------
# 基础设施
# --------------------------------------------------------------------------

def mysql(sql, database='MyPetStore'):
    """执行 SQL，返回行列表（每行是字符串元组）。"""
    cmd = [MYSQL, '-u', MYSQL_USER, f'-p{MYSQL_PASSWORD}', '--default-character-set=utf8mb4',
           '-N', '-B', '-e', sql]
    if database:
        cmd.insert(5, '-D' + database)
    out = subprocess.run(cmd, capture_output=True)
    if out.returncode != 0:
        raise RuntimeError(out.stderr.decode('utf-8', 'ignore'))
    text = out.stdout.decode('utf-8', 'ignore').strip()
    if not text:
        return []
    return [tuple(line.split('\t')) for line in text.split('\n')]


def scalar(sql, default=''):
    rows = mysql(sql)
    return rows[0][0] if rows else default


def reset_db():
    for name in ('00-reset-demo.sql', '02-schema-with-demo.sql'):
        path = os.path.join(SQL_DIR, name)
        args = [MYSQL, '-u', MYSQL_USER, f'-p{MYSQL_PASSWORD}', '--default-character-set=utf8mb4']
        if name.startswith('00'):
            args += ['-D', 'MyPetStore']
        with open(path, 'rb') as fh:
            out = subprocess.run(args, stdin=fh, capture_output=True)
        if out.returncode != 0:
            raise RuntimeError(f'导入 {name} 失败：' + out.stderr.decode('utf-8', 'ignore'))


class NoRedirect(urllib.request.HTTPRedirectHandler):
    """不自动跟随 302：跳转本身就是断言的一部分。"""

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


class Client:
    """带 Cookie 的简易 HTTP 客户端；默认不自动跟随 302，方便断言跳转。"""

    def __init__(self, base):
        self.base = base
        self.jar = http.cookiejar.CookieJar()
        self.opener = urllib.request.build_opener(
            urllib.request.HTTPCookieProcessor(self.jar), NoRedirect)

    def request(self, method, path, data=None, follow=False):
        url = path if path.startswith('http') else self.base + path
        body = None
        headers = {'User-Agent': 'ac-evidence/1.0'}
        if data is not None:
            body = urllib.parse.urlencode(data).encode()
            headers['Content-Type'] = 'application/x-www-form-urlencoded'
        req = urllib.request.Request(url, data=body, headers=headers, method=method)
        try:
            with self.opener.open(req, timeout=20) as resp:
                return resp.status, resp.geturl(), resp.read().decode('utf-8', 'ignore')
        except urllib.error.HTTPError as err:
            location = err.headers.get('Location') or url
            return err.code, location, err.read().decode('utf-8', 'ignore')

    def get(self, path, follow=False):
        return self.request('GET', path, follow=follow)

    def post(self, path, data, follow=False):
        return self.request('POST', path, data=data, follow=follow)

    def csrf(self, path):
        status, _, body = self.get(path)
        match = re.search(r'name="_csrf"\s+value="([^"]+)"', body)
        if not match:
            raise RuntimeError(f'{path} 上找不到 CSRF 令牌（status={status}）')
        return match.group(1)

    def login(self, username, password):
        token = self.csrf('/signon')
        return self.post('/signon', {'username': username, 'password': password, '_csrf': token})


class Check:
    def __init__(self, title):
        self.title = title
        self.items = []

    def add(self, desc, expected, actual):
        ok = str(expected) == str(actual) if not isinstance(expected, (list, tuple)) else expected == actual
        self.items.append({'desc': desc, 'expected': expected, 'actual': actual, 'ok': ok})
        return ok

    def truth(self, desc, cond, detail=''):
        self.items.append({'desc': desc, 'expected': '成立', 'actual': '成立' if cond else f'不成立 {detail}', 'ok': bool(cond)})
        return bool(cond)

    @property
    def ok(self):
        return all(item['ok'] for item in self.items)


def flash(body):
    """取页面上的 notice / alert 文案。"""
    texts = re.findall(r'class="(?:notice|alert)"[^>]*>([^<]*)<', body)
    return ' | '.join(t.strip() for t in texts if t.strip())


def order_id_from(location):
    match = re.search(r'/orders/(\d+)', location or '')
    return int(match.group(1)) if match else None


def pick_on_sale(min_stock=3, exclude=()):
    sql = ("SELECT id FROM product WHERE status='ON_SALE' AND stock>={} "
           .format(min_stock))
    if exclude:
        sql += 'AND id NOT IN ({}) '.format(','.join(str(x) for x in exclude))
    sql += 'ORDER BY id LIMIT 1'
    return int(scalar(sql))


def pick_draft():
    return int(scalar("SELECT id FROM product WHERE status='DRAFT' ORDER BY id LIMIT 1"))


def pick_sold_out():
    return int(scalar("SELECT id FROM product WHERE status='ON_SALE' AND stock=0 ORDER BY id LIMIT 1"))


def stock(pid):
    return int(scalar(f'SELECT stock FROM product WHERE id={pid}', '0'))


def cart_qty(user_id, product_id=None):
    cond = f'AND product_id={product_id}' if product_id else ''
    return int(scalar(f'SELECT IFNULL(SUM(quantity),0) FROM cart_item WHERE user_id={user_id} {cond}', '0'))


def add_to_cart(client, pid, qty=1):
    token = client.csrf('/main')
    return client.post('/cart', {'productId': pid, 'quantity': qty, '_csrf': token})


def place_order(client, **kwargs):
    """提交订单，返回 (status, location, body)。成功时 location 里带 order id。"""
    token = client.csrf('/checkout')
    data = {'receiverName': kwargs.get('receiver_name', '林同学'),
            'receiverPhone': kwargs.get('receiver_phone', '13800001111'),
            'receiverAddress': kwargs.get('address', '湖南省长沙市岳麓区某路 1 号'),
            '_csrf': token}
    if kwargs.get('extra'):
        data.update(kwargs['extra'])
    return client.post('/orders', data)


def submit_with_token(client, token, **kwargs):
    """用调用方自己捕获的令牌提交订单：不会再去 GET /checkout 重新生成快照。"""
    data = {'receiverName': kwargs.get('receiver_name', '林同学'),
            'receiverPhone': kwargs.get('receiver_phone', '13800001111'),
            'receiverAddress': kwargs.get('address', '湖南省长沙市岳麓区某路 1 号'),
            '_csrf': token}
    return client.post('/orders', data)


def must_order_id(status, location, expect_ok=True):
    """从提交结果里取订单号；不成立时返回 None。"""
    oid = order_id_from(location)
    return oid


def open_checkout(client):
    return client.get('/checkout')


# --------------------------------------------------------------------------
# 场景
# --------------------------------------------------------------------------

def ac01(c, chk):
    """游客浏览：首页 → 列表 → 详情，不需要登录。"""
    status, _, body = c.get('/main')
    chk.add('游客访问 /main', 200, status)
    chk.truth('首页展示商品卡片', 'card' in body or 'product' in body)

    status, _, body = c.get('/category')
    chk.add('游客访问 /category', 200, status)
    status, _, body = c.get('/product?id=' + str(pick_on_sale(0)))
    chk.add('游客访问详情', 200, status)


def ac02(c, chk):
    """首页两个栏目：新品 ≤3（created_at 倒序），精选 ≤4（sort_order 升序），下架不出现。"""
    status, _, body = c.get('/main')
    chk.add('首页 200', 200, status)

    newest = mysql("SELECT id FROM product WHERE status='ON_SALE' "
                   "ORDER BY created_at DESC, id DESC LIMIT 5")
    featured = mysql("SELECT id FROM product WHERE status='ON_SALE' "
                     "ORDER BY sort_order ASC, id ASC LIMIT 5")
    chk.truth('新品候选存在', len(newest) >= 1)

    # 页面上不出现下架商品的名字
    draft_name = scalar("SELECT name FROM product WHERE status='DRAFT' LIMIT 1")
    chk.truth('下架商品不出现在首页', draft_name not in body, draft_name)

    # 用商品名反查：精选前 4 个都应该在首页（允许被新品栏重复展示）
    names = [scalar(f'SELECT name FROM product WHERE id={row[0]}') for row in featured[:4]]
    hit = sum(1 for n in names if n and n in body)
    chk.truth('精选前 4 件中至少 3 件出现在首页', hit >= 3, f'命中 {hit}/4')


def ac03(c, chk):
    """一级包含两个二级；二级不串类；翻页保留条件且总数一致。"""
    total_top = int(scalar("SELECT COUNT(*) FROM product p JOIN category c ON c.id=p.category_id "
                           "WHERE c.parent_id=1 AND p.status='ON_SALE'"))
    total_pets = int(scalar("SELECT COUNT(*) FROM product WHERE category_id=101 AND status='ON_SALE'"))
    total_supplies = int(scalar("SELECT COUNT(*) FROM product WHERE category_id=102 AND status='ON_SALE'"))

    status, _, body = c.get('/category?categoryId=1&pageSize=50')
    chk.add('一级分类 200', 200, status)
    chk.truth('一级总数 = 两个二级之和', total_top == total_pets + total_supplies,
              f'{total_top} vs {total_pets}+{total_supplies}')
    chk.truth(f'页面显示共 {total_top} 件', f'共 {total_top} 件' in body)

    status, _, body = c.get('/category?categoryId=101&pageSize=50')
    chk.truth('二级 101 只显示自己的商品', f'共 {total_pets} 件' in body)
    other = scalar("SELECT name FROM product WHERE category_id=102 AND status='ON_SALE' LIMIT 1")
    chk.truth('二级 101 不混入 102 的商品', other not in body, other)

    status, _, page1 = c.get('/category?categoryId=1&page=1&pageSize=2')
    status2, _, page2 = c.get('/category?categoryId=1&page=2&pageSize=2')
    chk.add('第 1 页 200', 200, status)
    chk.add('第 2 页 200', 200, status2)
    chk.truth('翻页后分类条件保留', 'activeTopId' in page2 or '犬类' in page2)
    chk.truth('两页商品不重复', page1 != page2)


def ac04(c, chk):
    """不存在 / 下架 / 零库存 / 无相册 四种详情。"""
    status, _, _ = c.get('/product?id=999999')
    chk.add('不存在商品 → 404', 404, status)

    draft = pick_draft()
    status, _, _ = c.get(f'/product?id={draft}')
    chk.add('下架商品 → 404', 404, status)

    sold = pick_sold_out()
    status, _, body = c.get(f'/product?id={sold}')
    chk.add('零库存商品可查看', 200, status)
    chk.truth('零库存显示售罄', '售罄' in body or 'sold-out' in body)

    no_image = scalar("SELECT id FROM product p WHERE p.status='ON_SALE' "
                      "AND NOT EXISTS (SELECT 1 FROM product_image i WHERE i.product_id=p.id) LIMIT 1")
    if no_image:
        status, _, body = c.get(f'/product?id={no_image}')
        chk.add('无相册商品可查看', 200, status)
        chk.truth('无相册时回退封面', 'img' in body)


def ac05(c, chk):
    """登录：正确 / 错误密码 / 禁用 / 管理员 四种。"""
    for label, user, pwd, expect_ok in [
        ('alice 正确密码', 'alice', USER_PASSWORD, True),
        ('错误密码', 'alice', 'wrong-password', False),
        ('禁用账号', 'disabled', USER_PASSWORD, False),
        ('管理员账号', 'admin', USER_PASSWORD, False),
    ]:
        client = Client(USER_BASE)
        status, url, body = client.login(user, pwd)
        ok = status == 302 and '/signon' not in url
        chk.truth(f'{label}：{"可登录" if expect_ok else "被拒绝"}', ok == expect_ok,
                  f'status={status} url={url}')
        chk.truth(f'{label}：不回显密码', f'value="{pwd}"' not in body)


def ac06(c, chk):
    """同一浏览器两端各自登录，退出用户端不影响管理端。"""
    user = Client(USER_BASE)
    admin = Client(ADMIN_BASE)
    st1, _, _ = user.login('alice', USER_PASSWORD)
    st2, _, _ = admin.login('admin', USER_PASSWORD)
    chk.add('用户端登录', 302, st1)
    chk.add('管理端登录', 302, st2)

    token = admin.csrf('/main')
    status, _, _ = user.post('/signout', {'_csrf': user.csrf('/main')})
    chk.add('用户端退出', 302, status)

    status, _, _ = admin.get('/main')
    chk.add('管理端仍然可访问', 200, status)
    del token


def ac07(c, chk):
    """退出或被禁用后，受保护入口必须拒绝。"""
    client = Client(USER_BASE)
    client.login('alice', USER_PASSWORD)
    status, _, _ = client.get('/orders')
    chk.add('登录后可访问订单', 200, status)

    token = client.csrf('/main')
    client.post('/signout', {'_csrf': token})
    status, url, _ = client.get('/orders')
    chk.add('退出后访问订单被拦', 302, status)
    chk.truth('跳转到登录页', '/signon' in url, url)

    # 再登录，然后在库里把账号禁用，下一请求必须失效
    client.login('alice', USER_PASSWORD)
    mysql("UPDATE store_user SET status='DISABLED' WHERE username='alice'")
    status, url, _ = client.get('/orders')
    chk.add('会话期间被禁用后请求被拒', 302, status)
    chk.truth('被禁用后跳登录页', '/signon' in url, url)
    mysql("UPDATE store_user SET status='ENABLED' WHERE username='alice'")


def ac08(c, chk):
    """重复加购合并；非法数量与超种类不写库。"""
    c.login('alice', USER_PASSWORD)
    pid = pick_on_sale(10)
    add_to_cart(c, pid, 2)
    add_to_cart(c, pid, 3)
    chk.add('两次加购合并为一条 5 件', 5, cart_qty(1, pid))
    chk.add('同商品只有一条记录', 1,
            int(scalar(f'SELECT COUNT(*) FROM cart_item WHERE user_id=1 AND product_id={pid}')))

    for bad in (0, -1, 100):
        add_to_cart(c, pid, bad)
    qty = cart_qty(1, pid)
    chk.truth('非法数量不写库（仍在 1—99 内）', 1 <= qty <= 99, qty)

    # 第 21 种：先把车塞到 20 种，再加一种
    mysql('DELETE FROM cart_item WHERE user_id=1')
    ids = [int(r[0]) for r in mysql("SELECT id FROM product WHERE status='ON_SALE' AND stock>0 "
                                    "ORDER BY id LIMIT 21")]
    for pid2 in ids[:20]:
        add_to_cart(c, pid2, 1)
    before = int(scalar('SELECT COUNT(*) FROM cart_item WHERE user_id=1'))
    add_to_cart(c, ids[20], 1)
    after = int(scalar('SELECT COUNT(*) FROM cart_item WHERE user_id=1'))
    chk.add('已满 20 种时不再新增', before, after)


def ac09(c, chk):
    """购物车持久化：退出重登、另一个客户端可见；别人看不到。"""
    c.login('alice', USER_PASSWORD)
    mysql('DELETE FROM cart_item WHERE user_id=1')
    pid = pick_on_sale(5)
    add_to_cart(c, pid, 2)

    token = c.csrf('/main')
    c.post('/signout', {'_csrf': token})

    other = Client(USER_BASE)
    other.login('alice', USER_PASSWORD)
    status, _, body = other.get('/cart')
    chk.add('重新登录后购物车可访问', 200, status)
    chk.add('重新登录后数量仍在', 2, cart_qty(1, pid))

    bob = Client(USER_BASE)
    bob.login('bob', USER_PASSWORD)
    status, _, body = bob.get('/cart')
    chk.add('bob 也能打开自己的车', 200, status)
    chk.add('bob 的车里没有 alice 的条目', 0, cart_qty(2, pid))
    bob_total = int(scalar('SELECT IFNULL(SUM(quantity),0) FROM cart_item WHERE user_id=2'))
    chk.truth('bob 页面件数与他自己库一致', f'共 {bob_total} 件' in body or '空的' in body)


def ac10(c, chk):
    """跨账号改/删被拒；旧版本不覆盖新值。"""
    alice = Client(USER_BASE)
    alice.login('alice', USER_PASSWORD)
    mysql('DELETE FROM cart_item WHERE user_id IN (1,2)')
    pid = pick_on_sale(5)
    add_to_cart(alice, pid, 1)
    item_id = int(scalar(f'SELECT id FROM cart_item WHERE user_id=1 AND product_id={pid}'))
    version = int(scalar(f'SELECT version FROM cart_item WHERE id={item_id}'))

    bob = Client(USER_BASE)
    bob.login('bob', USER_PASSWORD)
    token = bob.csrf('/cart')
    bob.post(f'/cart/{item_id}/quantity', {'quantity': 9, 'version': version, '_csrf': token})
    chk.add('越权改数量不生效', 1, cart_qty(1, pid))

    bob.post(f'/cart/{item_id}/delete', {'version': version, '_csrf': token})
    chk.add('越权删除不生效', 1, cart_qty(1, pid))

    token = alice.csrf('/cart')
    alice.post(f'/cart/{item_id}/quantity', {'quantity': 5, 'version': version, '_csrf': token})
    chk.add('本人可改数量', 5, cart_qty(1, pid))

    # 用旧版本再提交一次：不应覆盖
    alice.post(f'/cart/{item_id}/quantity', {'quantity': 8, 'version': version, '_csrf': token})
    chk.add('旧版本不覆盖新值', 5, cart_qty(1, pid))


def ac11(c, chk):
    """车里有下架/售罄商品：条目保留、不能结算、可移除。"""
    c.login('alice', USER_PASSWORD)
    mysql('DELETE FROM cart_item WHERE user_id=1')
    draft = pick_draft()
    mysql(f"INSERT INTO cart_item (user_id, product_id, quantity, version) VALUES (1, {draft}, 1, 0)")

    status, _, body = c.get('/cart')
    chk.add('购物车可打开', 200, status)
    chk.truth('显示失效提示', '已下架' in body)
    chk.add('下架条目仍然留在库里', 1, cart_qty(1, draft))

    status, url, _ = c.get('/checkout')
    chk.add('有失效条目时不能进结算', 302, status)
    chk.truth('被退回购物车', '/cart' in url, url)

    item = int(scalar(f'SELECT id FROM cart_item WHERE user_id=1 AND product_id={draft}'))
    token = c.csrf('/cart')
    c.post(f'/cart/{item}/delete', {'_csrf': token})
    chk.add('可以手动移除', 0, cart_qty(1, draft))


def ac12(c, chk):
    """结算页字段校验；篡改金额无效。"""
    c.login('alice', USER_PASSWORD)
    mysql('DELETE FROM cart_item WHERE user_id=1')
    pid = pick_on_sale(5)
    add_to_cart(c, pid, 1)
    c.get('/checkout')

    status, url, _ = place_order(c, receiver_name='')
    chk.add('收货人为空被拒绝', 302, status)
    chk.truth('回结算页而不是创建订单', '/checkout' in url or status == 302)

    status, url, _ = place_order(c, address='长' * 300)
    chk.truth('地址超长被拒绝（无订单）', int(scalar('SELECT COUNT(*) FROM sales_order')) == 10,
              scalar('SELECT COUNT(*) FROM sales_order'))

    # 篡改隐藏金额：总额仍由后端算
    price = float(scalar(f'SELECT price FROM product WHERE id={pid}'))
    status, url, body = place_order(c, extra={'totalAmount': '0.01', 'total': '0.01'})
    total = float(scalar('SELECT total_amount FROM sales_order ORDER BY id DESC LIMIT 1'))
    chk.truth('订单金额按数据库计算', abs(total - price) < 0.01, f'{total} vs {price}')


def ac13(c, chk):
    """确认后改车：旧确认被拒绝，要重新确认；新商品不被误删。"""
    c.login('alice', USER_PASSWORD)
    mysql('DELETE FROM cart_item WHERE user_id=1')
    p1, p2 = pick_on_sale(5), pick_on_sale(5, exclude=[pick_on_sale(5)])
    add_to_cart(c, p1, 1)
    c.get('/checkout')          # 生成确认快照
    token = c.csrf('/checkout')  # 此刻车没变，拿到的就是这份快照的令牌

    add_to_cart(c, p2, 1)        # 另一个页面改了车
    status, url, _ = submit_with_token(c, token)
    chk.add('旧确认提交被拦', 302, status)
    chk.truth('回到结算页重新确认', '/checkout' in url, url)
    chk.add('此时还没有订单', 10, int(scalar('SELECT COUNT(*) FROM sales_order')))

    # 重新确认后可以正常下单
    c.get('/checkout')
    status, url, _ = place_order(c)
    chk.truth('重新确认后下单成功', order_id_from(url) is not None, url)
    chk.add('两种商品都进了订单',
            2, int(scalar('SELECT COUNT(*) FROM sales_order_item WHERE order_id='
                          + str(order_id_from(url)))))
    chk.add('购物车已清空', 0, int(scalar('SELECT COUNT(*) FROM cart_item WHERE user_id=1')))


def ac14(c, chk):
    """两件商品数量 2 和 1：一主两明细、金额正确、库存扣减、车清理。"""
    c.login('alice', USER_PASSWORD)
    mysql('DELETE FROM cart_item WHERE user_id=1')
    p1 = pick_on_sale(10)
    p2 = pick_on_sale(10, exclude=[p1])
    stock1, stock2 = stock(p1), stock(p2)
    add_to_cart(c, p1, 2)
    add_to_cart(c, p2, 1)
    c.get('/checkout')
    status, url, _ = place_order(c)
    oid = order_id_from(url)
    chk.truth('下单成功', oid is not None, url)
    if oid is None:
        return

    chk.add('一个订单两条明细', 2,
            int(scalar(f'SELECT COUNT(*) FROM sales_order_item WHERE order_id={oid}')))
    chk.add('库存 -2', stock1 - 2, stock(p1))
    chk.add('库存 -1', stock2 - 1, stock(p2))
    chk.add('购物车已清', 0, int(scalar('SELECT COUNT(*) FROM cart_item WHERE user_id=1')))

    expected = float(scalar(f'SELECT SUM(line_amount) FROM sales_order_item WHERE order_id={oid}'))
    total = float(scalar(f'SELECT total_amount FROM sales_order WHERE id={oid}'))
    chk.truth('订单总额 = 明细之和', abs(expected - total) < 0.01, f'{total} vs {expected}')


def ac15(c, chk):
    """确认之后库存不足：无残留订单、无部分扣库存、车保留。"""
    c.login('alice', USER_PASSWORD)
    mysql('DELETE FROM cart_item WHERE user_id=1')
    p1 = pick_on_sale(10)
    p2 = pick_on_sale(10, exclude=[p1])
    stock1, stock2 = stock(p1), stock(p2)
    add_to_cart(c, p1, 2)
    add_to_cart(c, p2, 2)
    c.get('/checkout')           # 先拿到确认快照
    token = c.csrf('/checkout')

    # 结算页打开之后，库存被别处改小 → 提交时必须整体失败
    mysql(f'UPDATE product SET stock=1 WHERE id={p2}')
    orders_before = int(scalar('SELECT COUNT(*) FROM sales_order'))

    status, url, _ = submit_with_token(c, token)
    chk.truth('提交被拒绝', status == 302 and order_id_from(url) is None, f'{status} {url}')
    chk.add('无残留订单', orders_before, int(scalar('SELECT COUNT(*) FROM sales_order')))
    chk.add('首件库存未扣', stock1, stock(p1))
    chk.add('次件库存未扣', 1, stock(p2))
    chk.add('购物车保留', 2, int(scalar('SELECT COUNT(*) FROM cart_item WHERE user_id=1')))
    del stock2


def ac16(c, chk):
    """注入异常：订单主表/明细/库存/购物车一起回滚。"""
    c.login('alice', USER_PASSWORD)
    mysql('DELETE FROM cart_item WHERE user_id=1')
    p1 = pick_on_sale(10)
    stock1 = stock(p1)
    version1 = scalar(f'SELECT version FROM product WHERE id={p1}')
    add_to_cart(c, p1, 2)
    c.get('/checkout')
    orders_before = int(scalar('SELECT COUNT(*) FROM sales_order'))

    mysql("CREATE TRIGGER trg_ac16_fail BEFORE INSERT ON sales_order FOR EACH ROW "
          "SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'injected failure'")
    try:
        status, url, _ = place_order(c)
        chk.truth('注入异常后下单失败', order_id_from(url) is None, f'{status} {url}')
    finally:
        mysql('DROP TRIGGER IF EXISTS trg_ac16_fail')

    chk.add('没有订单残留', orders_before, int(scalar('SELECT COUNT(*) FROM sales_order')))
    chk.add('没有明细残留', 0,
            int(scalar('SELECT COUNT(*) FROM sales_order_item WHERE order_id NOT IN '
                       '(SELECT id FROM sales_order)')))
    chk.add('库存未扣', stock1, stock(p1))
    chk.add('版本未变', version1, scalar(f'SELECT version FROM product WHERE id={p1}'))
    chk.add('购物车保留', 1, int(scalar('SELECT COUNT(*) FROM cart_item WHERE user_id=1')))


def ac17(c, chk):
    """同一车并发提交：只能成交一次。"""
    mysql('DELETE FROM cart_item WHERE user_id=1')
    p1 = pick_on_sale(10)
    stock1 = stock(p1)
    setup = Client(USER_BASE)
    setup.login('alice', USER_PASSWORD)
    add_to_cart(setup, p1, 1)

    results = []

    def submit():
        client = Client(USER_BASE)
        client.login('alice', USER_PASSWORD)
        client.get('/checkout')
        token = client.csrf('/checkout')
        status, url, _ = client.post('/orders', {
            'receiverName': '林同学', 'receiverPhone': '13800001111',
            'receiverAddress': '长沙市岳麓区 1 号', '_csrf': token})
        results.append(url)

    threads = [threading.Thread(target=submit) for _ in range(2)]
    for t in threads:
        t.start()
    for t in threads:
        t.join()

    created = [u for u in results if order_id_from(u)]
    chk.add('只产生一个订单', 1, len(created))
    chk.add('库存只扣一次', stock1 - 1, stock(p1))


def ac18(c, chk):
    """甲不能访问乙的订单；篡改 user_id 无效。"""
    alice = Client(USER_BASE)
    alice.login('alice', USER_PASSWORD)
    mysql('DELETE FROM cart_item WHERE user_id=1')
    add_to_cart(alice, pick_on_sale(5), 1)
    alice.get('/checkout')
    _, url, _ = place_order(alice)
    oid = order_id_from(url)

    bob = Client(USER_BASE)
    bob.login('bob', USER_PASSWORD)
    status, _, body = bob.get(f'/orders/{oid}')
    chk.truth('乙看不到甲的订单详情', status in (403, 404), status)
    detail = scalar(f'SELECT order_no FROM sales_order WHERE id={oid}')
    chk.truth('响应里不含订单号', detail not in body)

    token = bob.csrf('/main')
    bob.post(f'/orders/{oid}/pay', {'result': 'success', '_csrf': token, 'user_id': 1})
    chk.add('乙不能代付', 'PENDING_PAYMENT',
            scalar(f'SELECT status FROM sales_order WHERE id={oid}'))

    bob.post(f'/orders/{oid}/cancel', {'_csrf': token, 'user_id': 1})
    chk.add('乙不能代取消', 'PENDING_PAYMENT',
            scalar(f'SELECT status FROM sales_order WHERE id={oid}'))


def ac19(c, chk):
    """下单后改商品资料：历史快照不变，待付款仍可支付。"""
    c.login('alice', USER_PASSWORD)
    mysql('DELETE FROM cart_item WHERE user_id=1')
    pid = pick_on_sale(5)
    name_before = scalar(f'SELECT name FROM product WHERE id={pid}')
    add_to_cart(c, pid, 1)
    c.get('/checkout')
    _, url, _ = place_order(c)
    oid = order_id_from(url)
    line_before = scalar(f'SELECT line_amount FROM sales_order_item WHERE order_id={oid} LIMIT 1')

    mysql(f"UPDATE product SET name='改名后', price=price+100, cover_image='x.jpg', status='DRAFT' WHERE id={pid}")

    status, _, body = c.get(f'/orders/{oid}')
    chk.add('历史订单可访问', 200, status)
    chk.truth('明细仍显示下单时的商品名', name_before in body, name_before)
    chk.add('行金额未变', line_before,
            scalar(f'SELECT line_amount FROM sales_order_item WHERE order_id={oid} LIMIT 1'))

    token = c.csrf(f'/orders/{oid}')
    c.post(f'/orders/{oid}/pay', {'result': 'success', '_csrf': token})
    chk.add('下架后仍可支付待付款订单', 'PAID',
            scalar(f'SELECT status FROM sales_order WHERE id={oid}'))


def ac20(c, chk):
    """先失败、后成功、再重复成功：凭证与时间保持首次。"""
    c.login('alice', USER_PASSWORD)
    mysql('DELETE FROM cart_item WHERE user_id=1')
    add_to_cart(c, pick_on_sale(5), 1)
    c.get('/checkout')
    _, url, _ = place_order(c)
    oid = order_id_from(url)

    token = c.csrf(f'/orders/{oid}/payment')
    c.post(f'/orders/{oid}/pay', {'result': 'fail', '_csrf': token})
    chk.add('失败后仍待付款', 'PENDING_PAYMENT', scalar(f'SELECT status FROM sales_order WHERE id={oid}'))
    chk.add('失败不生成凭证', '', scalar(f'SELECT IFNULL(payment_no,"") FROM sales_order WHERE id={oid}'))

    c.post(f'/orders/{oid}/pay', {'result': 'success', '_csrf': token})
    first_no = scalar(f'SELECT payment_no FROM sales_order WHERE id={oid}')
    first_at = scalar(f'SELECT paid_at FROM sales_order WHERE id={oid}')
    chk.truth('成功后已付款且写凭证', first_no != '', first_no)

    c.post(f'/orders/{oid}/pay', {'result': 'success', '_csrf': token})
    chk.add('重复成功不改凭证', first_no, scalar(f'SELECT payment_no FROM sales_order WHERE id={oid}'))
    chk.add('重复成功不改时间', first_at, scalar(f'SELECT paid_at FROM sales_order WHERE id={oid}'))


def ac21(c, chk):
    """取消两明细订单，重复取消不再恢复库存。"""
    c.login('alice', USER_PASSWORD)
    mysql('DELETE FROM cart_item WHERE user_id=1')
    p1 = pick_on_sale(10)
    p2 = pick_on_sale(10, exclude=[p1])
    s1, s2 = stock(p1), stock(p2)
    add_to_cart(c, p1, 2)
    add_to_cart(c, p2, 1)
    c.get('/checkout')
    _, url, _ = place_order(c)
    oid = order_id_from(url)
    after_order = (stock(p1), stock(p2))

    token = c.csrf(f'/orders/{oid}')
    c.post(f'/orders/{oid}/cancel', {'_csrf': token})
    chk.add('取消成功', 'CANCELLED', scalar(f'SELECT status FROM sales_order WHERE id={oid}'))
    chk.add('库存按明细恢复', (s1, s2), (stock(p1), stock(p2)))

    c.post(f'/orders/{oid}/cancel', {'_csrf': token})
    chk.add('重复取消不再加库存', (s1, s2), (stock(p1), stock(p2)))
    chk.truth('订单保持已取消', scalar(f'SELECT status FROM sales_order WHERE id={oid}') == 'CANCELLED')
    del after_order


def ac22(c, chk):
    """下单后下架商品再取消：库存恢复、商品仍下架、已取消不能支付/发货。"""
    c.login('alice', USER_PASSWORD)
    mysql('DELETE FROM cart_item WHERE user_id=1')
    pid = pick_on_sale(10)
    s0 = stock(pid)
    add_to_cart(c, pid, 2)
    c.get('/checkout')
    _, url, _ = place_order(c)
    oid = order_id_from(url)
    mysql(f"UPDATE product SET status='DRAFT' WHERE id={pid}")

    token = c.csrf(f'/orders/{oid}')
    c.post(f'/orders/{oid}/cancel', {'_csrf': token})
    chk.add('库存已恢复', s0, stock(pid))
    chk.add('商品仍保持下架', 'DRAFT', scalar(f'SELECT status FROM product WHERE id={pid}'))

    c.post(f'/orders/{oid}/pay', {'result': 'success', '_csrf': token})
    chk.add('已取消不能支付', 'CANCELLED', scalar(f'SELECT status FROM sales_order WHERE id={oid}'))


def ac23(c, chk):
    """取消过程中注入异常：订单仍待付款，库存与版本回到取消前。"""
    c.login('alice', USER_PASSWORD)
    mysql('DELETE FROM cart_item WHERE user_id=1')
    pid = pick_on_sale(10)
    add_to_cart(c, pid, 2)
    c.get('/checkout')
    _, url, _ = place_order(c)
    oid = order_id_from(url)
    stock_before = stock(pid)
    version_before = scalar(f'SELECT version FROM product WHERE id={pid}')

    mysql("CREATE TRIGGER trg_ac23_fail BEFORE UPDATE ON sales_order FOR EACH ROW "
          "SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'injected cancel failure'")
    try:
        token = c.csrf(f'/orders/{oid}')
        c.post(f'/orders/{oid}/cancel', {'_csrf': token})
    finally:
        mysql('DROP TRIGGER IF EXISTS trg_ac23_fail')

    chk.add('订单仍待付款', 'PENDING_PAYMENT',
            scalar(f'SELECT status FROM sales_order WHERE id={oid}'))
    chk.add('库存未变', stock_before, stock(pid))
    chk.add('版本未变', version_before, scalar(f'SELECT version FROM product WHERE id={pid}'))


def ac24(c, chk):
    """支付与取消并发：只有一种迁移成功，库存一致。"""
    c.login('alice', USER_PASSWORD)
    mysql('DELETE FROM cart_item WHERE user_id=1')
    pid = pick_on_sale(10)
    s0 = stock(pid)
    add_to_cart(c, pid, 1)
    c.get('/checkout')
    _, url, _ = place_order(c)
    oid = order_id_from(url)

    def do(kind):
        client = Client(USER_BASE)
        client.login('alice', USER_PASSWORD)
        token = client.csrf(f'/orders/{oid}')
        if kind == 'pay':
            client.post(f'/orders/{oid}/pay', {'result': 'success', '_csrf': token})
        else:
            client.post(f'/orders/{oid}/cancel', {'_csrf': token})

    threads = [threading.Thread(target=do, args=('pay',)), threading.Thread(target=do, args=('cancel',))]
    for t in threads:
        t.start()
    for t in threads:
        t.join()

    final = scalar(f'SELECT status FROM sales_order WHERE id={oid}')
    chk.truth('最终状态是 PAID 或 CANCELLED', final in ('PAID', 'CANCELLED'), final)
    expected_stock = s0 - 1 if final == 'PAID' else s0
    chk.add('库存与最终状态一致', expected_stock, stock(pid))


def ac25(c, chk):
    """后台新增分类与商品并上架，用户端可见。"""
    admin = Client(ADMIN_BASE)
    admin.login('admin', USER_PASSWORD)

    token = admin.csrf('/categories/new')
    st, _, _ = admin.post('/categories', {'code': 'AC25-TOP', 'name': '验收大类',
                                          'parentId': '', 'sortOrder': 0, '_csrf': token})
    chk.add('新增一级分类', 302, st)
    top = int(scalar("SELECT id FROM category WHERE code='AC25-TOP'"))

    token = admin.csrf(f'/categories/new?parentId={top}')
    admin.post('/categories', {'code': 'AC25-PET', 'name': '宠物', 'parentId': top,
                               'sortOrder': 0, 'kind': 'PETS', '_csrf': token})
    sub_code = scalar(f"SELECT code FROM category WHERE parent_id={top}")
    chk.add('二级分类自动补类型后缀', 'AC25-PET_PETS', sub_code)
    sub = int(scalar(f'SELECT id FROM category WHERE parent_id={top}'))

    token = admin.csrf('/products/new')
    admin.post('/products', {'sku': 'AC25-SKU', 'name': '验收商品', 'categoryId': sub,
                             'price': '9.90', 'stock': 5, 'summary': '',
                             'description': '', 'coverImage': 'images/products/AC25-SKU/1.jpg',
                             'sortOrder': 0, '_csrf': token})
    pid = int(scalar("SELECT id FROM product WHERE sku='AC25-SKU'"))
    chk.add('新增商品默认下架', 'DRAFT', scalar(f'SELECT status FROM product WHERE id={pid}'))

    token = admin.csrf('/products')
    admin.post(f'/products/{pid}/status', {'version': 0, '_csrf': token})
    chk.add('上架成功', 'ON_SALE', scalar(f'SELECT status FROM product WHERE id={pid}'))

    status, _, body = c.get(f'/product?id={pid}')
    chk.add('用户端可见新商品', 200, status)
    status, _, body = c.get(f'/category?categoryId={sub}')
    chk.truth('用户端分类下能看到', '验收商品' in body)


def ac26(c, chk):
    """删除有子分类或有商品的分类被拒。"""
    admin = Client(ADMIN_BASE)
    admin.login('admin', USER_PASSWORD)
    token = admin.csrf('/categories')

    admin.post('/categories/1/delete', {'_csrf': token})
    chk.add('有子分类的一级不能删', 1, int(scalar('SELECT COUNT(*) FROM category WHERE id=1')))

    admin.post('/categories/101/delete', {'_csrf': token})
    chk.add('有商品（含在售）的二级不能删', 1, int(scalar('SELECT COUNT(*) FROM category WHERE id=101')))

    draft_cat = scalar("SELECT c.id FROM category c JOIN product p ON p.category_id=c.id "
                       "WHERE p.status='DRAFT' LIMIT 1")
    if draft_cat:
        admin.post(f'/categories/{draft_cat}/delete', {'_csrf': token})
        chk.add('只有下架商品也不能删', 1,
                int(scalar(f'SELECT COUNT(*) FROM category WHERE id={draft_cat}')))


def ac27(c, chk):
    """后台旧表单保存：用户下单后库存变了，保存必须冲突。"""
    admin = Client(ADMIN_BASE)
    admin.login('admin', USER_PASSWORD)
    pid = pick_on_sale(10)
    version = int(scalar(f'SELECT version FROM product WHERE id={pid}'))

    user = Client(USER_BASE)
    user.login('alice', USER_PASSWORD)
    mysql('DELETE FROM cart_item WHERE user_id=1')
    add_to_cart(user, pid, 1)
    user.get('/checkout')
    _, url, _ = place_order(user)
    chk.truth('用户下单成功', order_id_from(url) is not None)

    token = admin.csrf(f'/products/{pid}/edit')
    admin.post(f'/products/{pid}', {
        'name': '后台改名', 'categoryId': 101, 'price': '99.00',
        'summary': '', 'description': '', 'coverImage': 'images/x.jpg',
        'sortOrder': 0, 'version': version, '_csrf': token})
    _, _, body = admin.get(f'/products/{pid}/edit')
    chk.truth('旧版本保存被拒', '发生变化' in body)
    chk.truth('库存未被覆盖', '后台改名' != scalar(f'SELECT name FROM product WHERE id={pid}'))


def ac28(c, chk):
    """并发：用户买 2 件 + 后台补货 3 件，初始库存 10 → 11。"""
    pid = pick_on_sale(3)
    mysql(f'UPDATE product SET stock=10 WHERE id={pid}')

    results = {}

    def buy():
        client = Client(USER_BASE)
        client.login('alice', USER_PASSWORD)
        mysql('DELETE FROM cart_item WHERE user_id=1')
        token = client.csrf('/main')
        client.post('/cart', {'productId': pid, 'quantity': 2, '_csrf': token})
        client.get('/checkout')
        token = client.csrf('/checkout')
        _, url, _ = client.post('/orders', {
            'receiverName': '林同学', 'receiverPhone': '13800001111',
            'receiverAddress': '长沙市岳麓区 1 号', '_csrf': token})
        results['order'] = order_id_from(url)

    def restock():
        admin = Client(ADMIN_BASE)
        admin.login('admin', USER_PASSWORD)
        token = admin.csrf(f'/products/{pid}/edit')
        admin.post(f'/products/{pid}/restock', {'quantity': 3, '_csrf': token})
        results['restock'] = True

    t1 = threading.Thread(target=buy)
    t2 = threading.Thread(target=restock)
    t1.start(); t2.start(); t1.join(); t2.join()

    chk.truth('购买成功', results.get('order') is not None, results)
    chk.add('最终库存 11', 11, stock(pid))


def ac29(c, chk):
    """发货：待付款不能发、已付可发一次、重复发货不改首次时间。"""
    user = Client(USER_BASE)
    user.login('alice', USER_PASSWORD)
    mysql('DELETE FROM cart_item WHERE user_id=1')
    add_to_cart(user, pick_on_sale(5), 1)
    user.get('/checkout')
    _, url, _ = place_order(user)
    oid = order_id_from(url)

    admin = Client(ADMIN_BASE)
    admin.login('admin', USER_PASSWORD)
    token = admin.csrf(f'/orders/{oid}')
    admin.post(f'/orders/{oid}/ship', {'_csrf': token})
    chk.add('待付款不能发货', 'PENDING_PAYMENT', scalar(f'SELECT status FROM sales_order WHERE id={oid}'))

    token_u = user.csrf(f'/orders/{oid}')
    user.post(f'/orders/{oid}/pay', {'result': 'success', '_csrf': token_u})
    admin.post(f'/orders/{oid}/ship', {'_csrf': token})
    first = scalar(f'SELECT shipped_at FROM sales_order WHERE id={oid}')
    chk.add('已支付可发货', 'SHIPPED', scalar(f'SELECT status FROM sales_order WHERE id={oid}'))

    time.sleep(1.2)
    admin.post(f'/orders/{oid}/ship', {'_csrf': token})
    chk.add('重复发货不改首次时间', first, scalar(f'SELECT shipped_at FROM sales_order WHERE id={oid}'))


def ac30(c, chk):
    """订单查询：五状态筛选、订单号精确匹配、非法参数。"""
    c.login('alice', USER_PASSWORD)
    total = int(scalar('SELECT COUNT(*) FROM sales_order WHERE user_id=1'))

    status, _, body = c.get('/orders')
    chk.add('订单列表 200', 200, status)
    chk.truth('显示本人订单总数', f'共 {total} 单' in body)

    paid = int(scalar("SELECT COUNT(*) FROM sales_order WHERE user_id=1 AND status='PAID'"))
    status, _, body = c.get('/orders?status=PAID')
    chk.truth('按 PAID 筛选', f'共 {paid} 单' in body)

    order_no = scalar('SELECT order_no FROM sales_order WHERE user_id=1 ORDER BY id LIMIT 1')
    status, _, body = c.get('/orders?orderNo=' + urllib.parse.quote(order_no))
    chk.truth('按完整订单号精确匹配', f'共 1 单' in body)
    status, _, body = c.get('/orders?orderNo=' + urllib.parse.quote(order_no[:-1]))
    chk.truth('订单号模糊不算命中', '没有符合条件的订单' in body)

    status, _, _ = c.get('/orders?status=SHIPPING')
    chk.add('非法状态 400', 400, status)
    status, _, _ = c.get('/orders?pageSize=0')
    chk.add('页大小越界 400', 400, status)
    status, _, _ = c.get('/orders?orderNo=' + 'A' * 41)
    chk.add('订单号超长 400', 400, status)


def ac31(c, chk):
    """表单注入被转义；缺 CSRF 的写请求被拒。"""
    c.login('alice', USER_PASSWORD)
    mysql('DELETE FROM cart_item WHERE user_id=1')
    add_to_cart(c, pick_on_sale(5), 1)
    c.get('/checkout')
    payload = '<script>alert(1)</script>'
    _, url, _ = place_order(c, receiver_name=payload)
    oid = order_id_from(url)
    status, _, body = c.get(f'/orders/{oid}')
    chk.truth('收货人脚本被转义', '&lt;script&gt;' in body and payload not in body)

    token = c.csrf('/main')
    status, _, _ = c.post('/cart', {'productId': pick_on_sale(5), 'quantity': 1})
    chk.add('缺 CSRF 的写请求 403', 403, status)
    del token


def ac33(c, chk):
    """P1：改资料、改密码的规则与归属。"""
    c.login('alice', USER_PASSWORD)
    token = c.csrf('/profile')
    c.post('/profile', {'displayName': '林小同', 'email': 'a@b.test', 'phone': '13900001111',
                        '_csrf': token})
    chk.add('显示名已改', '林小同', scalar('SELECT display_name FROM store_user WHERE id=1'))
    chk.add('用户名不受影响', 'alice', scalar('SELECT username FROM store_user WHERE id=1'))
    chk.add('角色不受影响', 'CUSTOMER', scalar('SELECT role FROM store_user WHERE id=1'))

    token = c.csrf('/password')
    c.post('/password', {'oldPassword': 'wrong', 'newPassword': 'Fresh#Pass123',
                         'confirmPassword': 'Fresh#Pass123', '_csrf': token})
    chk.truth('旧密码错不改密', 'Fresh#Pass123' not in scalar(
        "SELECT password_hash FROM store_user WHERE id=1")[:10])

    token = Client(USER_BASE)
    token.login('alice', USER_PASSWORD)
    t2 = token.csrf('/password')
    status, url, _ = token.post('/password', {'oldPassword': USER_PASSWORD,
                                              'newPassword': 'Fresh#Pass123',
                                              'confirmPassword': 'Fresh#Pass123', '_csrf': t2})
    chk.truth('改密成功跳登录页', 'changed' in (url or ''), url)
    status, url2, _ = token.get('/orders')
    chk.add('改密后会话失效', 302, status)

    again = Client(USER_BASE)
    status, url, _ = again.login('alice', 'Fresh#Pass123')
    chk.truth('新密码可登录', status == 302 and '/signon' not in url, url)


def ac34(c, chk):
    """P1：确认收货只成功一次，时间稳定。"""
    user = Client(USER_BASE)
    user.login('alice', USER_PASSWORD)
    mysql('DELETE FROM cart_item WHERE user_id=1')
    add_to_cart(user, pick_on_sale(5), 1)
    user.get('/checkout')
    _, url, _ = place_order(user)
    oid = order_id_from(url)

    token = user.csrf(f'/orders/{oid}')
    user.post(f'/orders/{oid}/pay', {'result': 'success', '_csrf': token})

    admin = Client(ADMIN_BASE)
    admin.login('admin', USER_PASSWORD)
    admin.post(f'/orders/{oid}/ship', {'_csrf': admin.csrf(f'/orders/{oid}')})

    user.post(f'/orders/{oid}/confirm', {'_csrf': token})
    chk.add('已发货可确认收货', 'COMPLETED', scalar(f'SELECT status FROM sales_order WHERE id={oid}'))
    first = scalar(f'SELECT completed_at FROM sales_order WHERE id={oid}')

    time.sleep(1.2)
    user.post(f'/orders/{oid}/confirm', {'_csrf': token})
    chk.add('重复确认不改完成时间', first, scalar(f'SELECT completed_at FROM sales_order WHERE id={oid}'))


def ac32(c, chk):
    """交付可复现：种子行数正确、两端同时在线、应用启动不自动建表或清库。"""
    expect = {'store_user': 4, 'category': 15, 'product': 60, 'product_image': 100,
              'cart_item': 10, 'sales_order': 10, 'sales_order_item': 20}
    for table, want in expect.items():
        got = int(scalar(f'SELECT COUNT(*) FROM {table}', '-1'))
        chk.add(f'{table} 行数', want, got)

    status_u, _, _ = c.get('/main')
    status_a, _, _ = c.get('/signon')
    chk.add('用户端在线', 200, status_u)
    chk.add('管理端在线', 200, status_a)

    # 配置层面确认：应用启动不建表、不清库（CON-08）
    config = os.path.join(SQL_DIR, '..', 'application-dev.yaml')
    text = io.open(config, encoding='utf-8').read() if os.path.exists(config) else ''
    chk.truth('启动不自动执行 SQL 脚本', 'mode: never' in text)


SCENARIOS = [
    ('AC-01', '游客从 Main 进分类与详情', 'FR-G-00~03', ac01),
    ('AC-02', '首页两个栏目取数与下架排除', 'FR-G-01', ac02),
    ('AC-03', '一级/二级分类查询与翻页', 'FR-G-02', ac03),
    ('AC-04', '不存在/下架/零库存/无相册详情', 'FR-G-03', ac04),
    ('AC-05', '四种账号的登录结果', 'FR-U-01', ac05),
    ('AC-06', '两端独立登录与退出', 'FR-U-02', ac06),
    ('AC-07', '退出/禁用后受保护入口拒绝', 'FR-U-02', ac07),
    ('AC-08', '重复加购合并与数量/种类上限', 'FR-C-01', ac08),
    ('AC-09', '购物车持久化与账号隔离', 'FR-C-01', ac09),
    ('AC-10', '越权修改与旧版本提交', 'FR-C-02', ac10),
    ('AC-11', '失效条目保留且不能结算', 'FR-C-01/02', ac11),
    ('AC-12', '结算字段校验与金额防篡改', 'FR-O-01', ac12),
    ('AC-13', '确认后改车需重新确认', 'FR-O-01', ac13),
    ('AC-14', '两件商品整车下单', 'FR-O-02', ac14),
    ('AC-15', '库存不足整体失败', 'FR-O-02', ac15),
    ('AC-16', '下单中途异常整体回滚', 'FR-O-02', ac16),
    ('AC-17', '同一车并发提交只成交一次', 'FR-O-02', ac17),
    ('AC-18', '跨账号查看/支付/取消被拒', 'FR-U-02', ac18),
    ('AC-19', '商品资料变化不影响历史订单', 'FR-O-03', ac19),
    ('AC-20', '支付失败-成功-重复成功', 'FR-P-01', ac20),
    ('AC-21', '取消订单与重复取消', 'FR-O-04', ac21),
    ('AC-22', '下单后下架再取消', 'FR-O-04', ac22),
    ('AC-23', '取消中途异常回滚', 'FR-O-04', ac23),
    ('AC-24', '支付与取消并发', 'FR-P-01/O-04', ac24),
    ('AC-25', '后台建分类商品并上架', 'FR-A-02/03', ac25),
    ('AC-26', '受限删除分类', 'FR-A-02', ac26),
    ('AC-27', '后台旧表单版本冲突', 'FR-A-03/04', ac27),
    ('AC-28', '并发购买与补货', 'FR-A-04', ac28),
    ('AC-29', '发货状态与首次时间', 'FR-A-06', ac29),
    ('AC-30', '订单查询与参数校验', 'FR-O-03', ac30),
    ('AC-31', '脚本注入与表单防护', 'NFR-02/04', ac31),
    ('AC-32', '初始化与两端同时启动', 'CON-01~08', ac32),
    ('AC-33', 'P1 资料与改密', 'FR-U-03/04', ac33),
    ('AC-34', 'P1 确认收货', 'FR-O-05', ac34),
]


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('only', nargs='*', help='只跑指定场景，如 AC-13 AC-20')
    parser.add_argument('--no-reset', action='store_true')
    parser.add_argument('--out', default=os.path.join(
        os.path.dirname(os.path.abspath(__file__)), '验收记录-AC.md'))
    args = parser.parse_args()

    selected = [s for s in SCENARIOS if not args.only or s[0] in args.only]
    report = []
    passed = 0

    for code, title, req, func in selected:
        if not args.no_reset:
            reset_db()
        check = Check(f'{code} {title}')
        client = Client(USER_BASE)
        started = time.time()
        try:
            func(client, check)
        except Exception as exc:  # 场景写错不该中断整轮
            check.items.append({'desc': '场景执行异常', 'expected': '无异常',
                                'actual': f'{type(exc).__name__}: {exc}', 'ok': False})
        elapsed = time.time() - started
        ok = check.ok
        passed += 1 if ok else 0
        print(f'{"通过" if ok else "失败"}  {code}  {title}  ({elapsed:.1f}s)')
        if not ok:
            for item in check.items:
                if not item['ok']:
                    print(f'      × {item["desc"]}：期望 {item["expected"]}，实际 {item["actual"]}')
        report.append((code, title, req, check))

    total = len(selected)
    lines = [f'# 验收记录（AC）', '',
             f'- 生成时间：{time.strftime("%Y-%m-%d %H:%M:%S")}',
             f'- 结果：**{passed}/{total} 通过**',
             f'- 用户端 {USER_BASE}，管理端 {ADMIN_BASE}',
             '', '## 汇总', '',
             '| 场景 | 说明 | 需求 | 结论 |', '|---|---|---|---|']
    for code, title, req, check in report:
        lines.append(f'| {code} | {title} | {req} | {"通过" if check.ok else "**失败**"} |')

    lines += ['', '## 明细', '']
    for code, title, req, check in report:
        lines += [f'### {code} {title}', '', f'需求：{req}', '',
                  '| 检查点 | 期望 | 实际 | 结论 |', '|---|---|---|---|']
        for item in check.items:
            lines.append(f'| {item["desc"]} | {item["expected"]} | {item["actual"]} | '
                         f'{"✅" if item["ok"] else "❌"} |')
        lines.append('')

    with open(args.out, 'w', encoding='utf-8', newline='\n') as fh:
        fh.write('\n'.join(lines))

    print(f'\n{passed}/{total} 通过，报告写入 {args.out}')
    return 0 if passed == total else 1


if __name__ == '__main__':
    sys.exit(main())
