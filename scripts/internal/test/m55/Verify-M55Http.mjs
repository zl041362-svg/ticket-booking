// M5.5 后端真实 HTTP 核销与库对账脚本（草稿，待 Codex 实现落地后跑；也可 --baseline-ok 预演）。
// 隔离前提：base-url、MySQL 端口与库都由本脚本外部（Invoke-M55Http.ps1）新起的专用实例提供。
// 证据不含原始票码、口令和令牌。
import { execFileSync } from 'node:child_process';
import { writeFileSync, mkdirSync } from 'node:fs';
import { dirname } from 'node:path';
import { randomUUID } from 'node:crypto';

const opt = Object.fromEntries(process.argv.slice(2).map((a) => {
    const m = /^--([^=]+)(?:=(.*))?$/.exec(a);
    return m ? [m[1], m[2] ?? 'true'] : [a, ''];
}));
for (const k of ['base-url', 'mysql', 'mysql-port', 'db', 'user', 'password', 'admin-user', 'admin-password', 'evidence']) {
    if (!opt[k]) { console.error('缺少参数 --' + k); process.exit(2); }
}
const API = opt['base-url'].replace(/\/$/, '') + '/api/v1';
const baselineOk = opt['baseline-ok'] === 'true';
const checks = [];
const calls = [];
const failures = [];

function sql(q) {
    return execFileSync(opt.mysql, ['--no-defaults', '--protocol=TCP', '-h', '127.0.0.1', '-P', String(opt['mysql-port']),
        '-u', opt.user, '-p' + opt.password, '--default-character-set=utf8mb4', '-N', '-B', opt.db, '-e', q],
        { encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'] }).trim();
}
function sql1(q) { return sql(q).split(/\r?\n/)[0]; }

let current = null;
async function call(method, path, { token, body } = {}) {
    const headers = { Accept: 'application/json' };
    if (token) headers.Authorization = 'Bearer ' + token;
    if (body !== undefined) headers['Content-Type'] = 'application/json';
    const res = await fetch(API + path, { method, headers, body: body === undefined ? undefined : JSON.stringify(body) });
    const text = await res.text();
    let json = null; try { json = text ? JSON.parse(text) : null; } catch { /* keep null */ }
    current = { method, path, request: mask({ token: token ? '***' : undefined, body }), status: res.status,
        cacheControl: res.headers.get('cache-control'), body: mask(json) };
    calls.push(current);
    return { status: res.status, body: json, cacheControl: res.headers.get('cache-control') };
}

const secretValues = [];
function mask(v) {
    if (Array.isArray(v)) return v.map(mask);
    if (v && typeof v === 'object') {
        const out = {};
        for (const [k, val] of Object.entries(v)) {
            if (k === 'token' || k === 'password') out[k] = '***';
            else if (k === 'ticketCode' && typeof val === 'string') out[k] = val.slice(0, 3) + '***' + val.slice(-4);
            else out[k] = mask(val);
        }
        return out;
    }
    if (typeof v === 'string') for (const s of secretValues) v = v.split(s).join('***');
    return v;
}

function check(id, name, cond, detail) {
    const passed = !!cond;
    const safe = passed ? undefined : mask(detail);
    checks.push({ id, name, pass: passed, baselineOnly: false, detail: safe });
    if (!passed) failures.push(id + ' ' + name + (safe ? ' :: ' + safe : ''));
}
function checkM55(id, name, cond, detail) {
    if (baselineOk) { checks.push({ id, name, pass: null, skipped: '基线预演不支持 M5.5 字段' }); return; }
    check(id, name, cond, detail);
}
function expectStatus(res, status, code, label) {
    const ok = res.status === status && (code == null || res.body?.code === code);
    check(label, `${label} -> ${status}${code ? ' ' + code : ''}`, ok, `实际 ${res.status} ${res.body?.code ?? ''} ${JSON.stringify(mask(res.body))}`);
    return ok;
}
const bj = (offsetMs = 0) => new Date(Date.now() + offsetMs + 8 * 3600 * 1000).toISOString().slice(0, 19) + '+08:00';
const bjLocal = (ms) => new Date(ms + 8 * 3600 * 1000).toISOString().slice(0, 19).replace('T', ' ');
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

const suffix = randomUUID().replace(/-/g, '').slice(0, 8).toUpperCase();
const attractionCode = 'M55H-' + suffix;
const otherAttractionCode = 'M55X-' + suffix;
const sessionCode = 'M55S-' + suffix;
const rid = (tag) => `m55h-${suffix}-${tag}`;
const REFUND_RULE = '场次开始前且整单未核销，可申请整单退票。';
const touristPassword = 'M55-Only-Tourist-' + suffix;
const checkerPassword = 'M55-Only-Checker-' + suffix;

const summary = {};
try {
    // ---------- 1. 管理员建夹具 ----------
    const admin = (await call('POST', '/admin/auth/login', { body: { username: opt['admin-user'], password: opt['admin-password'] } }));
    expectStatus(admin, 200, null, 'S01 管理员登录');
    secretValues.push(admin.body?.token ?? '');
    const adminToken = admin.body.token;
    secretValues.push(touristPassword, checkerPassword);

    for (const [code, name, tag] of [[attractionCode, 'M5.5 后端核销测试景区', 'a'], [otherAttractionCode, 'M5.5 越权对照景区', 'b']]) {
        const r = await call('POST', '/admin/attractions', { token: adminToken, body: {
            requestId: rid('attr-' + tag), code, name, region: '测试省核销市', description: 'M5.5 隔离 HTTP 夹具',
            openingHours: '08:00-18:00', notice: 'M5.5 核销测试公告', refundRule: REFUND_RULE } });
        expectStatus(r, 201, null, 'S01 建景点 ' + tag);
    }
    const session = await call('POST', '/admin/sessions', { token: adminToken, body: {
        requestId: rid('session'), sessionCode, attractionCode, startsAt: bj(20 * 60_000),
        endsAt: bj(80 * 60_000), salesCutoffAt: bj(15 * 60_000), capacity: 20, reason: 'M5.5 后端核销夹具' } });
    expectStatus(session, 201, null, 'S01 建场次');
    const type = await call('POST', `/admin/sessions/${sessionCode}/ticket-types`, { token: adminToken, body: {
        requestId: rid('type'), code: 'ADULT', name: '普通票', unitPriceFen: 8000, refundPolicyCode: 'FULL_REFUND_BEFORE_START' } });
    expectStatus(type, 201, null, 'S01 建票种');

    async function tourist(tag) {
        const username = ('m55t' + suffix + tag).toLowerCase();
        const reg = await call('POST', '/auth/register', { body: { username, password: touristPassword } });
        expectStatus(reg, 201, null, 'S01 注册游客 ' + tag);
        const login = await call('POST', '/auth/login', { body: { username, password: touristPassword } });
        expectStatus(login, 200, null, 'S01 游客登录 ' + tag);
        secretValues.push(login.body.token);
        return { username, token: login.body.token };
    }
    async function checker(tag, codes) {
        const username = ('m55c' + suffix + tag).toLowerCase();
        const created = await call('POST', '/admin/checkers', { token: adminToken, body: {
            requestId: rid('checker-' + tag), username, password: checkerPassword, attractionCodes: codes } });
        expectStatus(created, 201, null, 'S01 建核销员 ' + tag);
        const login = await call('POST', '/checker/auth/login', { body: { username, password: checkerPassword } });
        expectStatus(login, 200, null, 'S01 核销员登录 ' + tag);
        secretValues.push(login.body.token);
        return { username, token: login.body.token };
    }
    const t1 = await tourist('a');
    const t2 = await tourist('b');
    const c1 = await checker('a', [attractionCode]);
    const c2 = await checker('b', [otherAttractionCode]);

    async function paidOrder(user, tag, quantity) {
        const created = await call('POST', '/orders', { token: user.token, body: {
            requestId: rid('order-' + tag), sessionCode, ticketTypeCode: 'ADULT', quantity } });
        expectStatus(created, 201, null, 'S02 下单 ' + tag);
        const orderNo = created.body.orderNo;
        const paid = await call('POST', `/orders/${orderNo}/mock-payment`, { token: user.token, body: {
            requestId: rid('pay-' + tag), amountFen: created.body.totalPriceFen } });
        expectStatus(paid, 200, null, 'S02 支付 ' + tag);
        const issuance = await call('GET', `/orders/${orderNo}/issuance`, { token: user.token });
        expectStatus(issuance, 200, null, 'S02 出票 ' + tag);
        secretValues.push(...issuance.body.tickets.map((t) => t.ticketCode));
        const tickets = [...issuance.body.tickets].sort((a, b) => a.ordinal - b.ordinal)
            .map((t) => ({ ordinal: t.ordinal, code: t.ticketCode, status: t.status }));
        return { orderNo, tickets, issuance };
    }
    // 旧版请求形状：不带 expectedUnitPriceFen / expectedPolicyCode，模拟升级前客户端下的单
    const two = await paidOrder(t1, 'two', 2);
    const closed = await paidOrder(t1, 'closed', 2);
    const ended = await paidOrder(t1, 'ended', 2);
    const frozen = await paidOrder(t1, 'frozen', 2);
    const unauth = await paidOrder(t1, 'unauth', 1);
    check('S02', '旧版请求形状可下单并出票', two.tickets.length === 2 && two.tickets[0].ordinal === 1 && two.tickets[1].ordinal === 2);

    // ---------- 2. 未开场 ----------
    let r = await call('POST', '/checker/redemptions/preview', { token: c1.token, body: { ticketCode: two.tickets[0].code } });
    check('S03', '未开场预检拒绝', r.status === 200 && r.body.canConfirm === false && r.body.code === 'SESSION_NOT_STARTED', JSON.stringify(r.body));
    r = await call('POST', '/checker/redemptions/confirm', { token: c1.token, body: { ticketCode: two.tickets[0].code, requestId: rid('early') } });
    expectStatus(r, 409, 'SESSION_NOT_STARTED', 'S03 未开场确认拒绝');

    // 退款冻结单先申请（此时仍在开场前）
    r = await call('POST', `/orders/${frozen.orderNo}/refund-applications`, { token: t1.token, body: { requestId: rid('refund-apply') } });
    expectStatus(r, 201, null, 'S04 冻结单申请退票');

    // 把各单的入场时段改为当前：专用夹具库里只动本轮订单的时间快照
    const now = Date.now();
    const inWindow = `starts_at='${bjLocal(now - 10 * 60_000)}', ends_at='${bjLocal(now + 50 * 60_000)}', sales_cutoff_at='${bjLocal(now - 11 * 60_000)}'`;
    sql(`UPDATE ticket_orders SET ${inWindow} WHERE order_no IN ('${two.orderNo}','${closed.orderNo}','${frozen.orderNo}')`);
    sql(`UPDATE ticket_orders SET starts_at='${bjLocal(now - 60 * 60_000)}', ends_at='${bjLocal(now - 1000)}', sales_cutoff_at='${bjLocal(now - 61 * 60_000)}' WHERE order_no='${ended.orderNo}'`);
    const windowCheck = sql(`SELECT CONCAT(COUNT(*),'|',(SELECT COUNT(*) FROM ticket_orders WHERE order_no='${two.orderNo}' AND starts_at < UTC_TIMESTAMP(6) IS NOT NULL)) FROM ticket_orders WHERE order_no='${two.orderNo}'`);
    summary.timeAdjust = { note: '专库夹具：UPDATE ticket_orders 入场时段快照', windowCheck };

    // ---------- 3. 票面与预检票序 ----------
    r = await call('GET', `/orders/${two.orderNo}/issuance`, { token: t1.token });
    check('S05', '旧单出票保持兼容形状且有逐票字段', r.status === 200 && r.body.tickets.length === 2
        && r.body.tickets.every((t, i) => t.ordinal === i + 1 && t.ticketCode.startsWith('ET-') && typeof t.canDisplayCode === 'boolean' && typeof t.canRedeem === 'boolean'));
    r = await call('POST', '/checker/redemptions/preview', { token: c1.token, body: { ticketCode: two.tickets[0].code } });
    check('S05', '窗口内预检通过', r.status === 200 && r.body.canConfirm === true && r.body.ticketStatus === 'UNUSED', JSON.stringify(r.body));
    checkM55('S05', '预检返回票序=1', r.body.ordinal === 1, JSON.stringify(r.body));
    checkM55('S05', '预检返回总数=2', r.body.ticketCount === 2, JSON.stringify(r.body));
    const preview2 = await call('POST', '/checker/redemptions/preview', { token: c1.token, body: { ticketCode: two.tickets[1].code } });
    check('S05', '第二张预检可确认', preview2.status === 200 && preview2.body.canConfirm === true, JSON.stringify(preview2.body));
    checkM55('S05', '第二张预检票序=2', preview2.body.ordinal === 2, JSON.stringify(preview2.body));
    check('S05', '预检响应禁止缓存', preview2.cacheControl === 'no-store', preview2.cacheControl);

    // ---------- 4. 两票核销、复扫、重放、找回 ----------
    const quotaBefore = sql(`SELECT CONCAT_WS(',',capacity,available_count,reserved_count,sold_count) FROM visit_sessions WHERE code='${sessionCode}'`);
    const quotaEventsBefore = sql1(`SELECT COUNT(*) FROM session_quota_events WHERE session_id=(SELECT id FROM visit_sessions WHERE code='${sessionCode}')`);
    const transitionsBefore = sql1(`SELECT COUNT(*) FROM order_state_transitions WHERE order_id IN (SELECT id FROM ticket_orders WHERE session_id=(SELECT id FROM visit_sessions WHERE code='${sessionCode}'))`);

    const c1r = await call('POST', '/checker/redemptions/confirm', { token: c1.token, body: { ticketCode: two.tickets[0].code, requestId: rid('two-1') } });
    expectStatus(c1r, 201, null, 'S06 第一张确认');
    check('S06', '第一张确认进度 1/2', c1r.body?.usedCount === 1 && c1r.body?.ticketCount === 2 && c1r.body?.replayed === false, JSON.stringify(c1r.body));
    check('S06', '确认响应禁止缓存', c1r.cacheControl === 'no-store', c1r.cacheControl);
    const c2r = await call('POST', '/checker/redemptions/confirm', { token: c1.token, body: { ticketCode: two.tickets[1].code, requestId: rid('two-2') } });
    expectStatus(c2r, 201, null, 'S06 第二张确认');
    check('S06', '第二张确认进度 2/2', c2r.body?.usedCount === 2 && c2r.body?.ticketCount === 2, JSON.stringify(c2r.body));
    check('S06', '逐票状态 USED/USED', sql(`SELECT GROUP_CONCAT(t.status ORDER BY t.ordinal) FROM electronic_tickets t JOIN ticket_orders o ON o.id=t.order_id WHERE o.order_no='${two.orderNo}'`) === 'USED,USED');
    check('S06', '凭证数=2 且进度流水=1,2', sql1(`SELECT GROUP_CONCAT(r.used_count ORDER BY r.used_count) FROM ticket_redemptions r JOIN electronic_tickets t ON t.id=r.ticket_id JOIN ticket_orders o ON o.id=t.order_id WHERE o.order_no='${two.orderNo}'`) === '1,2'
        && sql1(`SELECT GROUP_CONCAT(r.ticket_count ORDER BY r.used_count) FROM ticket_redemptions r JOIN electronic_tickets t ON t.id=r.ticket_id JOIN ticket_orders o ON o.id=t.order_id WHERE o.order_no='${two.orderNo}'`) === '2,2');

    r = await call('POST', '/checker/redemptions/preview', { token: c1.token, body: { ticketCode: two.tickets[0].code } });
    check('S07', '复扫预检拒绝', r.status === 200 && r.body.canConfirm === false && r.body.code === 'TICKET_ALREADY_USED', JSON.stringify(r.body));
    r = await call('POST', '/checker/redemptions/confirm', { token: c1.token, body: { ticketCode: two.tickets[0].code, requestId: rid('two-again') } });
    expectStatus(r, 409, 'TICKET_ALREADY_USED', 'S07 复扫确认拒绝');
    check('S07', '复扫后凭证数仍为 2', sql1(`SELECT COUNT(*) FROM ticket_redemptions r JOIN electronic_tickets t ON t.id=r.ticket_id JOIN ticket_orders o ON o.id=t.order_id WHERE o.order_no='${two.orderNo}'`) === '2');

    const redemptionNo = c1r.body.redemptionNo;
    r = await call('POST', '/checker/redemptions/confirm', { token: c1.token, body: { ticketCode: two.tickets[0].code, requestId: rid('two-1') } });
    check('S08', '同请求重放返回原凭证', r.status === 200 && r.body.replayed === true && r.body.redemptionNo === redemptionNo && r.body.usedCount === 1, JSON.stringify(r.body));
    const conflict = await call('POST', '/checker/redemptions/confirm', { token: c1.token, body: { ticketCode: two.tickets[1].code, requestId: rid('two-1') } });
    expectStatus(conflict, 409, 'REQUEST_CONFLICT', 'S08 同请求换票冲突');
    const found = await call('GET', `/checker/redemptions/by-request/${rid('two-1')}`, { token: c1.token });
    check('S08', '原标识找回同凭证', found.status === 200 && found.body.redemptionNo === redemptionNo && found.cacheControl === 'no-store');
    const otherFound = await call('GET', `/checker/redemptions/by-request/${rid('two-1')}`, { token: c2.token });
    expectStatus(otherFound, 404, null, 'S08 其他核销员按原标识查不到');
    const unknownFound = await call('GET', `/checker/redemptions/by-request/${rid('unknown')}`, { token: c1.token });
    expectStatus(unknownFound, 404, null, 'S08 未知请求标识 404');
    check('S08', '重放与冲突未新增凭证', sql1(`SELECT COUNT(*) FROM ticket_redemptions r JOIN electronic_tickets t ON t.id=r.ticket_id JOIN ticket_orders o ON o.id=t.order_id WHERE o.order_no='${two.orderNo}'`) === '2');

    // ---------- 5. 越权 ----------
    r = await call('POST', '/checker/redemptions/preview', { token: c2.token, body: { ticketCode: unauth.tickets[0].code } });
    expectStatus(r, 403, 'ATTRACTION_NOT_AUTHORIZED', 'S09 未授权景点预检');
    r = await call('POST', '/checker/redemptions/confirm', { token: c2.token, body: { ticketCode: unauth.tickets[0].code, requestId: rid('unauth') } });
    expectStatus(r, 403, 'ATTRACTION_NOT_AUTHORIZED', 'S09 未授权景点确认');
    r = await call('POST', '/checker/redemptions/confirm', { token: t1.token, body: { ticketCode: unauth.tickets[0].code, requestId: rid('tourist') } });
    expectStatus(r, 403, 'FORBIDDEN', 'S09 游客角色拒绝');
    check('S09', '越权未写库', sql1(`SELECT COUNT(*) FROM ticket_redemptions r JOIN electronic_tickets t ON t.id=r.ticket_id JOIN ticket_orders o ON o.id=t.order_id WHERE o.order_no='${unauth.orderNo}'`) === '0');

    // ---------- 6. 手输/图片/摄像头共用 API + 闭园 ----------
    r = await call('POST', '/checker/redemptions/preview', { token: c1.token, body: { ticketCode: closed.tickets[0].code, source: 'manual' } });
    check('S10', '手输来源预检通过', r.status === 200 && r.body.canConfirm === true);
    r = await call('POST', '/checker/redemptions/confirm', { token: c1.token, body: { ticketCode: closed.tickets[0].code, requestId: rid('src-image'), source: 'image' } });
    expectStatus(r, 201, null, 'S10 图片来源确认（同一 API）');
    sql(`INSERT INTO attraction_closures(attraction_id,kind,starts_at,ends_at,published_at_utc,reason,notice,version) SELECT id,'TEMPORARY_CLOSURE','${bjLocal(now - 10 * 60_000)}','${bjLocal(now + 30 * 60_000)}',UTC_TIMESTAMP(6),'M5.5 测试闭园','M5.5 测试公告',1 FROM attractions WHERE code='${attractionCode}'`);
    r = await call('POST', '/checker/redemptions/preview', { token: c1.token, body: { ticketCode: closed.tickets[1].code } });
    check('S11', '闭园预检拒绝', r.status === 200 && r.body.canConfirm === false && r.body.code === 'TEMPORARY_CLOSURE', JSON.stringify(r.body));
    r = await call('POST', '/checker/redemptions/confirm', { token: c1.token, body: { ticketCode: closed.tickets[1].code, requestId: rid('closed') } });
    expectStatus(r, 409, 'TEMPORARY_CLOSURE', 'S11 闭园确认拒绝');
    sql(`UPDATE attraction_closures SET reopened_at_utc=UTC_TIMESTAMP(6) WHERE attraction_id=(SELECT id FROM attractions WHERE code='${attractionCode}')`);
    r = await call('POST', '/checker/redemptions/confirm', { token: c1.token, body: { ticketCode: closed.tickets[1].code, requestId: rid('src-camera'), source: 'camera' } });
    expectStatus(r, 201, null, 'S11 闭园解除后摄像头来源确认（同一 API）');

    // ---------- 7. 截止与冻结 ----------
    r = await call('POST', '/checker/redemptions/preview', { token: c1.token, body: { ticketCode: ended.tickets[0].code } });
    check('S12', '截止预检拒绝', r.status === 200 && r.body.canConfirm === false && r.body.code === 'SESSION_ENDED', JSON.stringify(r.body));
    r = await call('POST', '/checker/redemptions/confirm', { token: c1.token, body: { ticketCode: ended.tickets[0].code, requestId: rid('ended') } });
    expectStatus(r, 409, 'SESSION_ENDED', 'S12 截止确认拒绝');
    r = await call('POST', '/checker/redemptions/preview', { token: c1.token, body: { ticketCode: frozen.tickets[0].code } });
    check('S13', '退票冻结预检拒绝', r.status === 200 && r.body.canConfirm === false && r.body.code === 'REFUND_FROZEN', JSON.stringify(r.body));
    r = await call('POST', '/checker/redemptions/confirm', { token: c1.token, body: { ticketCode: frozen.tickets[0].code, requestId: rid('frozen') } });
    expectStatus(r, 409, 'REFUND_FROZEN', 'S13 冻结确认拒绝');

    // ---------- 8. 库存与流水对账 ----------
    const quotaAfter = sql(`SELECT CONCAT_WS(',',capacity,available_count,reserved_count,sold_count) FROM visit_sessions WHERE code='${sessionCode}'`);
    const quotaEventsAfter = sql1(`SELECT COUNT(*) FROM session_quota_events WHERE session_id=(SELECT id FROM visit_sessions WHERE code='${sessionCode}')`);
    const transitionsAfter = sql1(`SELECT COUNT(*) FROM order_state_transitions WHERE order_id IN (SELECT id FROM ticket_orders WHERE session_id=(SELECT id FROM visit_sessions WHERE code='${sessionCode}'))`);
    check('S14', '票额未被核销改变', quotaBefore === quotaAfter && quotaAfter === '20,11,0,9', `${quotaBefore} -> ${quotaAfter}`);
    check('S14', '票额流水未被核销新增', quotaEventsBefore === quotaEventsAfter, `${quotaEventsBefore} -> ${quotaEventsAfter}`);
    check('S14', '订单状态流水未被核销新增', transitionsBefore === transitionsAfter, `${transitionsBefore} -> ${transitionsAfter}`);
    const totalRedemptions = sql1(`SELECT COUNT(*) FROM ticket_redemptions r JOIN electronic_tickets t ON t.id=r.ticket_id JOIN ticket_orders o ON o.id=t.order_id JOIN visit_sessions s ON s.id=o.session_id WHERE s.code='${sessionCode}'`);
    const totalEvents = sql1(`SELECT COUNT(*) FROM electronic_ticket_events e JOIN electronic_tickets t ON t.id=e.ticket_id JOIN ticket_orders o ON o.id=t.order_id JOIN visit_sessions s ON s.id=o.session_id WHERE s.code='${sessionCode}' AND e.event_kind='REDEEMED'`);
    check('S14', '凭证=4、REDEEMED 事件=4', totalRedemptions === '4' && totalEvents === '4', `${totalRedemptions} / ${totalEvents}`);
    const intended = "('" + rid('two-1') + "','" + rid('two-2') + "','" + rid('src-image') + "','" + rid('src-camera') + "')";
    check('S14', '凭证请求标识恰为四笔成功请求', sql1(`SELECT COUNT(*) FROM ticket_redemptions WHERE request_id IN ${intended}`) === '4'
        && sql1(`SELECT COUNT(DISTINCT r.request_id) FROM ticket_redemptions r JOIN electronic_tickets t ON t.id=r.ticket_id JOIN ticket_orders o ON o.id=t.order_id WHERE o.session_id=(SELECT id FROM visit_sessions WHERE code='${sessionCode}')`) === '4');
    check('S14', '订单状态未被核销改写', sql1(`SELECT COUNT(*) FROM ticket_orders o JOIN visit_sessions s ON s.id=o.session_id WHERE s.code='${sessionCode}' AND o.status='PAID'`) === '4'
        && sql1(`SELECT status FROM ticket_orders WHERE order_no='${frozen.orderNo}'`) === 'REFUND_REVIEWING');
    summary.redemptions = Number(totalRedemptions);
    summary.quota = { before: quotaBefore, after: quotaAfter };

    summary.failures = failures;
    summary.passed = checks.filter((c) => c.pass === true).length;
    summary.failed = checks.filter((c) => c.pass === false).length;
    summary.skipped = checks.filter((c) => c.skipped).length;
} catch (e) {
    failures.push('脚本异常: ' + (e && e.stack ? e.stack : String(e)));
    summary.failures = failures;
    summary.error = String(e);
} finally {
    const out = { at: new Date().toISOString(), mode: baselineOk ? 'baseline-dry-run' : 'm55', summary, checks, calls };
    mkdirSync(dirname(opt.evidence), { recursive: true });
    writeFileSync(opt.evidence, JSON.stringify(out, null, 2));
    console.log(JSON.stringify(summary, null, 2));
    console.log('EVIDENCE=' + opt.evidence);
    process.exit(failures.length ? 1 : 0);
}
