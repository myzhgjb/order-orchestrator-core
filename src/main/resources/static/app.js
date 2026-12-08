/* 订单全流程编排工作台 · 原生 JS，无框架、无 CDN */

const FLOW = [
    { key: 'create', label: '创建订单' },
    { key: 'validate', label: '风控校验' },
    { key: 'reserve', label: '锁定库存' },
    { key: 'pay', label: '支付确认' },
    { key: 'pick', label: '仓库拣货' },
    { key: 'ship', label: '发货出库' },
    { key: 'transit', label: '物流在途' },
    { key: 'deliver', label: '签收结算' }
];

const STATE_META = {
    CREATED: ['gray', '已创建'],
    RESERVED: ['amber', '待支付'],
    PAID: ['blue', '待发货'],
    SHIPPED: ['blue', '已发货'],
    DELIVERED: ['green', '已签收'],
    CLOSED: ['green', '已关单'],
    CANCELLED: ['red', '已取消']
};

const state = { selectedId: null, orders: [], detail: null, approvals: [], dashboard: null };

/* ------------------------------ 工具 ------------------------------ */

async function api(path, options = {}) {
    const opts = Object.assign({ headers: { 'Content-Type': 'application/json' } }, options);
    const res = await fetch(path, opts);
    const text = await res.text();
    let data = null;
    try { data = text ? JSON.parse(text) : null; } catch (e) { data = { message: text }; }
    if (!res.ok) { throw new Error((data && data.message) || ('请求失败 ' + res.status)); }
    return data;
}

function toast(msg, isErr = false) {
    const el = document.getElementById('toast');
    el.textContent = msg;
    el.className = 'toast show' + (isErr ? ' err' : '');
    clearTimeout(el._timer);
    el._timer = setTimeout(() => { el.className = 'toast'; }, 3600);
}

function esc(s) {
    if (s === null || s === undefined) return '';
    return String(s).replace(/[&<>"']/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' })[c]);
}

function badge(text, color) { return `<span class="badge ${color}">${esc(text)}</span>`; }

function yuan(v) {
    const n = Number(v || 0);
    return '¥' + n.toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 });
}

function clock(iso) {
    if (!iso) return '';
    return String(iso).replace('T', ' ').slice(11, 19);
}

/* ------------------------------ 数据 ------------------------------ */

async function reload(keep = true, preferred = null) {
    const [dashboard, orders, approvals] = await Promise.all([
        api('/api/dashboard'), api('/api/orders'), api('/api/approvals')
    ]);
    state.dashboard = dashboard;
    state.orders = orders;
    state.approvals = approvals;

    const preferOk = preferred && orders.some(o => o.id === preferred);
    if (preferOk) {
        state.selectedId = preferred;
    } else if (!keep || !state.selectedId || !orders.some(o => o.id === state.selectedId)) {
        const anomaly = orders.find(o => o.anomalous);
        state.selectedId = anomaly ? anomaly.id : (orders.length ? orders[0].id : null);
    }
    if (state.selectedId) {
        state.detail = await api('/api/orders/' + encodeURIComponent(state.selectedId));
    } else {
        state.detail = null;
    }
    render();
}

/* ------------------------------ 渲染 ------------------------------ */

function render() {
    renderKpis();
    renderList();
    renderDetail();
    const d = state.dashboard || {};
    document.getElementById('timeoutBadge').textContent = '支付超时 ' + (d.payTimeoutSeconds || 0) + 's';
    document.getElementById('cpBadge').textContent = '检查点 run ' + (d.checkpointRuns || 0) +
        ' · 幂等键 ' + (d.idempotencyEntries || 0);
}

function renderKpis() {
    const d = state.dashboard || {};
    const items = [
        { label: '订单总数', value: d.total || 0, foot: '全渠道订单统一编排', cls: '' },
        { label: '待支付', value: d.pendingPay || 0, foot: '超时自动释放库存', cls: 'warn' },
        { label: '待发货', value: d.pendingShip || 0, foot: '含补偿回滚的异常单', cls: 'warn' },
        { label: '已签收', value: d.signed || 0, foot: '签收后自动结算关单', cls: 'ok' },
        { label: '异常 / 交易额', value: d.anomalies || 0, foot: '待审批 ¥' + (d.approvalThresholdYuan || '0') + ' 以上 · 交易额 ¥' + (d.gmvYuan || '0.00'), cls: 'bad' }
    ];
    document.getElementById('kpis').innerHTML = items.map(i => `
        <div class="kpi ${i.cls}">
            <div class="label">${esc(i.label)}</div>
            <div class="value">${esc(i.value)}</div>
            <div class="foot">${esc(i.foot)}</div>
        </div>`).join('');
}

function renderList() {
    const box = document.getElementById('orderList');
    if (!state.orders.length) {
        box.innerHTML = '<div class="empty">暂无订单，点右上角「一键造演示单」</div>';
        return;
    }
    box.innerHTML = state.orders.map(o => {
        const meta = STATE_META[o.state] || ['gray', o.state];
        const active = o.id === state.selectedId ? ' active' : '';
        return `
        <div class="order-item${active}" data-id="${esc(o.id)}">
            <div class="row1">
                <span class="name">${esc(o.skuName)}</span>
                ${badge(meta[1], meta[0])}
            </div>
            <div class="meta">
                <span>${esc(o.orderNo)}</span>
                <span>× ${o.qty}</span>
                <span>${yuan(o.amountYuan)}</span>
                ${o.anomalous ? '<span style="color:#dc2626">异常</span>' : ''}
                ${o.overdue ? '<span style="color:#d97706">超时</span>' : ''}
            </div>
        </div>`;
    }).join('');
    box.querySelectorAll('.order-item').forEach(el => {
        el.addEventListener('click', async () => {
            state.selectedId = el.dataset.id;
            state.detail = await api('/api/orders/' + encodeURIComponent(state.selectedId));
            render();
        });
    });
}

function renderFlow(order, completed) {
    const done = new Set(completed || []);
    const firstMissing = FLOW.findIndex(f => !done.has(f.key));
    return `<div class="flow">` + FLOW.map((f, i) => {
        let cls = 'flow-step';
        if (done.has(f.key)) cls += ' done';
        if (order.anomalous && f.key === 'ship') cls += ' fail';
        else if (i === firstMissing) cls += ' current';
        return `<div class="${cls}">
            <div class="dot">${i + 1}</div>
            <div class="lbl">${esc(f.label)}</div>
            <div class="flow-line"></div>
        </div>`;
    }).join('') + `</div>`;
}

function renderDetail() {
    const box = document.getElementById('detail');
    if (!state.detail || !state.detail.order) {
        box.innerHTML = `<div class="empty big"><div class="empty-icon">◷</div><p>选择左侧订单查看 8 步执行链路与补偿面板</p></div>`;
        return;
    }
    const d = state.detail;
    const o = d.order;
    const meta = STATE_META[o.state] || ['gray', o.state];
    const approval = state.approvals.find(a => a.entityId === o.id && a.decision === 'PENDING');

    box.innerHTML = `
        <div class="detail-head">
            <div class="detail-title">
                <h3>${esc(o.skuName)} <span style="font-size:13px;color:#64748b;font-weight:500">× ${o.qty}</span></h3>
                <div class="sub">
                    <span>${esc(o.orderNo)}</span>
                    <span>${esc(o.channel)} · ${esc(o.customer)}</span>
                    <span>第 ${o.cpSeq} 帧检查点</span>
                </div>
            </div>
            <div class="detail-actions">
                ${badge(meta[1], meta[0])}
                ${o.anomalous ? badge('异常待补偿', 'red') : ''}
                <button class="btn blue" id="btnAdvance">推进流程</button>
                <button class="btn" id="btnCrash">模拟崩溃</button>
                <button class="btn" id="btnResume">从检查点恢复</button>
            </div>
        </div>

        <div class="section">
            <div class="section-title">8 步执行链路</div>
            ${renderFlow(o, d.completedSteps)}
        </div>

        <div class="section">
            <div class="section-title">商品与金额</div>
            <div class="grid-3">
                <div class="info-box">
                    <div class="k">商品</div>
                    <div class="v">${esc(o.skuName)}</div>
                    <div class="kv-row"><span>SKU 编码</span><b>${esc(o.skuCode)}</b></div>
                    <div class="kv-row"><span>数量</span><b>× ${o.qty}</b></div>
                </div>
                <div class="info-box">
                    <div class="k">金额</div>
                    <div class="v">${yuan(o.amountYuan)}</div>
                    <div class="kv-row"><span>实付</span><b>${yuan(o.paidYuan)}</b></div>
                    <div class="kv-row"><span>支付流水</span><b>${esc(o.paymentNo || '未支付')}</b></div>
                </div>
                <div class="info-box">
                    <div class="k">物流</div>
                    <div class="v">${esc(o.carrier)}</div>
                    <div class="kv-row"><span>运单号</span><b>${esc(o.waybillNo || '未发货')}</b></div>
                    <div class="kv-row"><span>仓库</span><b>${esc(o.warehouse)}</b></div>
                </div>
            </div>
        </div>

        <div class="section">
            <div class="section-title">操作与补偿</div>
            <div class="grid-2">
                <div class="action-panel">
                    <div class="ap-title">主流程动作</div>
                    <div class="ap-desc">每个动作都会追加检查点；支付与发货带幂等键，重复点击不会产生第二笔。</div>
                    <div class="ap-actions">
                        <button class="btn blue" id="btnPay" ${['RESERVED', 'PAID', 'SHIPPED', 'DELIVERED', 'CLOSED', 'CANCELLED'].includes(o.state) ? '' : 'disabled'}>支付（幂等）</button>
                        <button class="btn" id="btnShip" ${o.state === 'PAID' ? '' : 'disabled'}>发货（幂等）</button>
                        <button class="btn" id="btnShipFail" ${o.state === 'PAID' ? '' : 'disabled'}>模拟发货失败</button>
                        <button class="btn green" id="btnDeliver" ${o.state === 'SHIPPED' ? '' : 'disabled'}>签收关单</button>
                        <button class="btn red" id="btnCancel" ${o.state === 'CREATED' || o.state === 'RESERVED' || o.state === 'PAID' ? '' : 'disabled'}>取消</button>
                    </div>
                </div>
                <div class="action-panel ${o.anomalous ? 'alert' : ''}">
                    <div class="ap-title">异常补偿面板 ${o.anomalous ? badge('需要处理', 'red') : badge('无异常', 'green')}</div>
                    <div class="ap-desc">${esc(o.anomalyReason || '库存已锁定，物流正常；发生拒收时这里会出现回滚与重试入口。')}</div>
                    <div class="ap-actions">
                        <button class="btn amber" id="btnRelease" ${o.stockReserved ? '' : 'disabled'}>释放预留库存</button>
                        <button class="btn green" id="btnRetry" ${o.anomalous ? '' : 'disabled'}>重试发货</button>
                    </div>
                </div>
            </div>
        </div>

        ${approval ? renderApproval(approval) : ''}

        <div class="section">
            <div class="section-title">幂等键</div>
            <div class="chips">${(d.idempotencyKeys || []).length
                ? d.idempotencyKeys.map(k => `<span class="chip ${k.includes('DONE') ? 'ok' : 'warn'}">${esc(k)}</span>`).join('')
                : '<span class="chip">尚未产生外部副作用</span>'}</div>
        </div>

        <div class="grid-2" style="margin-top:22px">
            <div>
                <div class="section-title">检查点时间线（${(d.checkpoints || []).length} 条）</div>
                ${renderCheckpoints(d.checkpoints)}
            </div>
            <div>
                <div class="section-title">审计日志（${(d.audit || []).length} 条）</div>
                ${renderAudit(d.audit)}
            </div>
        </div>
    `;

    bindActions(o, approval);
}

function renderApproval(ap) {
    return `<div class="section">
        <div class="approval-card">
            <div class="ac-title">🔒 大额补偿需人工确认 ${badge('PENDING', 'amber')}</div>
            <div class="ac-sum">${esc(ap.summary)}（审批号 ${esc(ap.approvalId)} · 金额 ${yuan(ap.amountYuan)}）</div>
            <div class="ac-actions">
                <input id="approveComment" placeholder="审批意见（可选）" />
                <button class="btn green" id="btnApprove" data-id="${esc(ap.approvalId)}">批准并重试发货</button>
                <button class="btn red" id="btnReject" data-id="${esc(ap.approvalId)}">驳回并取消</button>
            </div>
        </div>
    </div>`;
}

function renderCheckpoints(cps) {
    if (!cps || !cps.length) return '<div class="empty">暂无检查点</div>';
    return `<div class="timeline">` + cps.slice().reverse().map((c, i) => `
        <div class="tl-item ${i === 0 ? 'hi' : ''} ${c.step === 'compensate' ? 'bad' : ''}">
            <div class="tl-top">
                <span class="tl-step">#${c.seq} ${esc(c.step)}</span>
                ${badge(c.state, 'gray')}
                <span class="tl-time">${clock(c.createdAt)}</span>
            </div>
        </div>`).join('') + `</div>`;
}

function renderAudit(events) {
    if (!events || !events.length) return '<div class="empty">暂无审计记录</div>';
    return `<div class="timeline">` + events.slice().reverse().map(e => `
        <div class="tl-item ${e.result === 'FAIL' ? 'bad' : ''}">
            <div class="tl-top">
                <span class="tl-step">${esc(e.action)}</span>
                <span class="tl-time">${esc(e.actor)} · ${clock(e.at)}</span>
            </div>
            <div class="tl-detail">${esc(e.detail || '')}${e.durationMs ? ' · ' + e.durationMs + 'ms' : ''}</div>
        </div>`).join('') + `</div>`;
}

/* ------------------------------ 动作绑定 ------------------------------ */

function act(btn, fn) { if (btn) btn.addEventListener('click', fn); }

function bindActions(o, approval) {
    const id = encodeURIComponent(o.id);
    const wrap = (fn, okMsg) => async () => {
        try { const r = await fn(); await reload(true, o.id); toast(typeof okMsg === 'function' ? okMsg(r) : okMsg); }
        catch (e) { toast(e.message, true); }
    };

    act(document.getElementById('btnAdvance'), wrap(() => api(`/api/orders/${id}/advance`, { method: 'POST' }), '流程已推进'));
    act(document.getElementById('btnCrash'), wrap(async () => {
        const r = await api(`/api/orders/${id}/crash`, { method: 'POST' });
        return r;
    }, r => `已模拟强杀：内存上下文清除，磁盘保留 ${r.checkpointCount} 条检查点`));
    act(document.getElementById('btnResume'), wrap(() => api(`/api/orders/${id}/resume`, { method: 'POST' }),
        r => `已从检查点恢复：状态 ${r.order.state}`));

    act(document.getElementById('btnPay'), wrap(() => api(`/api/orders/${id}/pay`, { method: 'POST' }),
        r => `支付完成，流水 ${r.order.paymentNo}（重复点击返回同一笔）`));
    act(document.getElementById('btnShip'), wrap(() => api(`/api/orders/${id}/ship`, { method: 'POST' }),
        r => r.duplicated ? `幂等命中：仍是运单 ${r.order.waybillNo}` : r.message));
    act(document.getElementById('btnShipFail'), wrap(() => api(`/api/orders/${id}/ship?fail=true`, { method: 'POST' }),
        r => r.message));
    act(document.getElementById('btnDeliver'), wrap(() => api(`/api/orders/${id}/deliver`, { method: 'POST' }),
        '已签收并结算关单'));
    act(document.getElementById('btnCancel'), async () => {
        try { await api(`/api/orders/${id}/cancel?reason=运营取消`, { method: 'POST' }); await reload(true, o.id); toast('订单已取消，库存已归还'); }
        catch (e) { toast(e.message, true); }
    });
    act(document.getElementById('btnRelease'), wrap(() => api(`/api/orders/${id}/release-stock`, { method: 'POST' }),
        '已释放预留库存'));
    act(document.getElementById('btnRetry'), wrap(() => api(`/api/orders/${id}/retry-ship`, { method: 'POST' }),
        r => r.message));

    act(document.getElementById('btnApprove'), async () => {
        const comment = (document.getElementById('approveComment') || {}).value || '同意重试发货';
        try {
            const r = await api(`/api/approvals/${encodeURIComponent(approval.approvalId)}/approve`, {
                method: 'POST', body: JSON.stringify({ operator: '财务主管', comment })
            });
            await reload(true, o.id);
            toast('已批准，订单重新发货：运单 ' + (r.order && r.order.waybillNo ? r.order.waybillNo : '—'));
        } catch (e) { toast(e.message, true); }
    });
    act(document.getElementById('btnReject'), async () => {
        try {
            await api(`/api/approvals/${encodeURIComponent(approval.approvalId)}/reject`, {
                method: 'POST', body: JSON.stringify({ operator: '财务主管', comment: '金额过大，转线下' })
            });
            await reload(true, o.id);
            toast('已驳回，订单取消并回滚库存');
        } catch (e) { toast(e.message, true); }
    });
}

/* ------------------------------ 顶栏 ------------------------------ */

document.getElementById('btnSeed').addEventListener('click', async () => {
    const btn = document.getElementById('btnSeed');
    btn.disabled = true; btn.textContent = '生成中…';
    try {
        await api('/api/seed', { method: 'POST' });
        await reload(false);
        toast('已生成 4 张不同状态的演示订单');
    } catch (e) { toast(e.message, true); }
    finally { btn.disabled = false; btn.textContent = '一键造演示单'; }
});

document.getElementById('btnScan').addEventListener('click', async () => {
    try {
        const r = await api('/api/scan-timeouts', { method: 'POST' });
        await reload();
        toast(r.count ? `扫描完成：自动取消并释放库存 ${r.count} 单` : '扫描完成：没有超时未支付订单');
    } catch (e) { toast(e.message, true); }
});

document.getElementById('btnReset').addEventListener('click', async () => {
    try {
        await api('/api/reset', { method: 'POST' });
        state.selectedId = null;
        await reload(false);
        toast('演示数据已重置');
    } catch (e) { toast(e.message, true); }
});

document.getElementById('btnNew').addEventListener('click', async () => {
    try {
        const r = await api('/api/orders', {
            method: 'POST',
            body: JSON.stringify({
                channel: '自营', customer: '新客户', skuCode: 'SKU-N01',
                skuName: '桌面收纳盒', qty: 2, amountYuan: 159.00
            })
        });
        await reload(true, r.order.id);
        toast('已创建订单 ' + r.order.orderNo);
    } catch (e) { toast(e.message, true); }
});

/* ------------------------------ 启动 ------------------------------ */

(async function boot() {
    try {
        const hashId = decodeURIComponent((location.hash || '').replace('#', ''));
        await reload(true, hashId || null);
    } catch (e) {
        toast('初始化失败：' + e.message, true);
    }
})();
