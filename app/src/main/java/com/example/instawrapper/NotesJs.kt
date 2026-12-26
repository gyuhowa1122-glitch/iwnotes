package com.example.instawrapper

/**
 * ノート検出のための本番用注入 JS。
 *
 * 調査で確定した方式:
 *  - 起点は「<ユーザー> がノートをシェアしました」を含む 80 文字以内で
 *    一番小さい要素(ヘッダー行)。
 *  - 枠の境界はそこから上に 6 階層以内で、高さ 400px を超えない範囲で
 *    一番外側の祖先。
 *  - 本文は枠全体のテキストからヘッダー行と操作欄の文言を除いた残り。
 *  - 投稿者名と経過時間はヘッダー行の正規表現で分解。
 *  - 重複判定キーは投稿者名 + 経過時間 + 本文の先頭 200 文字。
 *
 * class 名には一切依存しない。日本語の定型文のみを手掛かりにする。
 */
internal object NotesJs {

    val SCRIPT: String = """
(function() {
    if (!window.__iwNotes) { window.__iwNotes = { _lastInbox: {} }; }
    // SPA 遷移後の再注入時は、タイマーを動かし直してすぐ再検出する。
    if (window.__iwNotes.restart) {
        try { window.__iwNotes.restart(); } catch (e) {}
        return;
    }

    // 「記録済みかどうか」の判定はアプリ側の NoteStore だけが持つ。
    // ここで localStorage に記録済みフラグを持つと、履歴を消去しても
    // フラグだけが残り、そのノートが二度と送られなくなるため持たない。
    // (送るたびにアプリ側が重複を弾くので、ここでは1回の走査内の重複だけ除く)

    function textOf(el) {
        return (el && el.textContent || '')
            .replace(/\s+/g, ' ')
            .trim();
    }

    function collectHeads() {
        var all = document.querySelectorAll('span, div, p');
        var heads = [];
        for (var i = 0; i < all.length; i++) {
            var t = textOf(all[i]);
            if (t.indexOf('がノートをシェアしました') < 0 || t.length > 80) { continue; }
            var deepest = true;
            for (var j = 0; j < all.length; j++) {
                if (i === j) { continue; }
                var u = textOf(all[j]);
                if (u.indexOf('がノートをシェアしました') < 0 || u.length > 80) { continue; }
                if (all[j] !== all[i] && all[i].contains && all[i].contains(all[j])) { deepest = false; break; }
            }
            if (!deepest) { continue; }
            var dup = false;
            for (var d = 0; d < heads.length; d++) {
                if (heads[d] === all[i] || heads[d].contains(all[i]) || all[i].contains(heads[d])) {
                    if (textOf(heads[d]).length <= textOf(all[i]).length) { dup = true; }
                    else { heads[d] = all[i]; dup = true; }
                    break;
                }
            }
            if (!dup) { heads.push(all[i]); }
        }
        return heads;
    }

    // DM 一覧の上部にあるノート棚から、表示されているノートをまとめて拾う。
    // タップされなくても一覧が描画されただけで記録できることが目的。
    // 手掛かりは class 名ではなく、アバター画像とその前後にある文字の位置だけ。
    function collectInboxNotes() {
        var res = [];
        var inboxDbg = { imgs: 0, cands: 0, texts: 0, withPair: 0, reason: 'start' };
        try {
            var nowIb = Date.now();
            var imgs = document.querySelectorAll('img');
            inboxDbg.imgs = imgs.length;
            var used = [];
            for (var ck = 0; ck < imgs.length; ck++) {
                try {
                    var ir = imgs[ck].getBoundingClientRect();
                    if (!ir || ir.width < 60 || ir.width > 100) { continue; }
                    if (ir.height < 60 || ir.height > 100) { continue; }
                    // 画面外に出ている棚は対象外(表示されているものだけ)。
                    if (ir.bottom <= 0 || ir.top >= window.innerHeight) { continue; }
                    if (inboxDbg.cands === 0) {
                        inboxDbg.firstTop = Math.round(ir.top);
                        inboxDbg.firstW = Math.round(ir.width);
                        inboxDbg.innerH = window.innerHeight;
                    }
                    inboxDbg.cands++;

                    // 1項目ぶんの枠。li が最適。取れなければ高さから逆算する。
                    var item = imgs[ck].closest ? imgs[ck].closest('li') : null;
                    if (item) {
                        var br = item.getBoundingClientRect();
                        if (!br || br.height < 100 || br.height > 240 ||
                            br.width < 70 || br.width > 220) { item = null; }
                    }
                    if (!item) {
                        var walk = imgs[ck];
                        for (var up = 0; up < 6 && walk.parentElement; up++) {
                            walk = walk.parentElement;
                            var pr = walk.getBoundingClientRect();
                            if (pr && pr.height >= 100 && pr.height <= 240 &&
                                pr.width >= 70 && pr.width <= 220) { item = walk; break; }
                        }
                    }
                    if (!item) { continue; }

                    var dupItem = false;
                    for (var ui = 0; ui < used.length; ui++) {
                        if (used[ui] === item) { dupItem = true; break; }
                    }
                    if (dupItem) { continue; }
                    used.push(item);

                    var itemRect = item.getBoundingClientRect();
                    var avatarBottom = ir.top + ir.height;
                    var author = '';
                    var parts = [];
                    var leaves = item.querySelectorAll('span, div, p');
                    for (var li = 0; li < leaves.length; li++) {
                        var el = leaves[li];
                        // 文字を持つ最深要素だけを対象にし、親の重複を避ける。
                        if (el.querySelector && el.querySelector('span, div, p')) { continue; }
                        var lr = el.getBoundingClientRect();
                        if (!lr || lr.width <= 0 || lr.height <= 0) { continue; }
                        var s = textOf(el);
                        inboxDbg.texts++;
                        if (!s) { continue; }
                        if (lr.top >= avatarBottom - 2 && lr.height <= 30 && lr.width >= 20) {
                            // アバターの下にくる文字 = 表示名。
                            if (!author) { author = s; }
                        } else if (lr.bottom <= ir.top + 24 && lr.top >= itemRect.top - 8 &&
                            lr.height <= 44 && lr.width >= 12) {
                            // アバター上端の少し下まで許容する。音楽(曲名+アーティスト名)に
                            // 本文を足した3行目の吹き出しでも、本文を取りこぼさないため。
                            // (表示名はこの範囲には入らないので取り違えない)
                            // アバターの上の文字 = ノート本文(吹き出し)。
                            // 曲つきノートは「太字の曲名 + 薄い色のアーティスト名」で
                            // 描かれるため、本文と分けるのに必要な見た目も取っておく。
                            parts.push({
                                top: lr.top,
                                left: lr.left,
                                s: s,
                                el: el,
                                color: textColorOf(el),
                                weight: fontWeightOf(el)
                            });
                        }
                    }
                    parts.sort(function (a, b) { return (a.top - b.top) || (a.left - b.left); });
                    // 自分のノートが未入力のとき、Instagram は定型のリクエスト文を
                    // 薄い色(secondary)で吹き出しに出す。本物のノート本文は必ず
                    // 通常の文字色(primary)なので、先頭行の色で見分けて定型文は残さない。
                    if (parts.length > 0 && isPlaceholderBody(parts[0].el)) {
                        inboxDbg.skipped = (inboxDbg.skipped || 0) + 1;
                        inboxDbg.lastSkipped = parts[0].s.substring(0, 30);
                        continue;
                    }
                    var ibBody = '';
                    for (var pi = 0; pi < parts.length; pi++) {
                        ibBody += (ibBody ? ' ' : '') + parts[pi].s;
                    }
                    ibBody = cleanInboxBody(ibBody);
                    // 曲つきノートは「太字の曲名 + 薄い色のアーティスト名」で描かれる。
                    // 本文と混ぜずに分けておき、履歴画面では ♪ 付きで表示できるようにする。
                    var primaryRgb2 = primaryTextRgb();
                    var musicParts = [];
                    var textParts = [];
                    for (var pi2 = 0; pi2 < parts.length; pi2++) {
                        var pp = parts[pi2];
                        var pc = parseRgb(pp.color);
                        var isSecondary = !!(primaryRgb2 && pc) &&
                            !(pc[0] === primaryRgb2[0] && pc[1] === primaryRgb2[1] && pc[2] === primaryRgb2[2]);
                        if (pp.weight >= 600) {
                            musicParts.push(pp.s);
                        } else if (musicParts.length > 0 && isSecondary) {
                            musicParts.push(pp.s);
                        } else {
                            textParts.push(pp.s);
                        }
                    }
                    var ibMusic = musicParts.join(' ').trim();
                    if (!author) {
                        author = (imgs[ck].getAttribute('alt') || '')
                            .replace(/のプロフィール写真$/, '').trim();
                    }
                    // 自分のノートだけは表示名が「自分のノート」となっている。
                    if (author === '自分のノート') { author = '自分'; }
                    if (!ibBody || !author) { continue; }
                    inboxDbg.withPair++;
                    var ibKey = 'inbox|' + author + '|' + ibBody.substring(0, 200);
                    var dupKey = false;
                    for (var di = 0; di < res.length; di++) {
                        if (res[di].dedupeKey === ibKey) { dupKey = true; break; }
                    }
                    if (dupKey) { continue; }
                    res.push({
                        author: author,
                        timeAgo: '',
                        postedAt: nowIb,
                        body: ibBody.substring(0, 5000),
                        music: ibMusic.substring(0, 500),
                        dedupeKey: ibKey
                    });
                } catch (eItem) {
                    inboxDbg.reason = 'err:' + (eItem && eItem.message);
                }
            }
            inboxDbg.reason = res.length > 0 ? 'ok' : 'empty';
        } catch (e) {
            inboxDbg.reason = 'outer:' + (e && e.message);
        }
        try { window.__iwNotes._lastInbox = inboxDbg; } catch (eDbg) {}
        return res;
    }

    // 棚の本文から、曲ノートに付く音波アイコンの説明文を取り除く。
    function cleanInboxBody(s) {
        return s
            .replace(/振動しながら[^ ]*アイコン/g, ' ')
            .replace(/振動しながら[\s\S]*?アイコン/g, ' ')
            .replace(/三本の垂直バー[^ ]*/g, ' ')
            .replace(/3本の垂直バー[^ ]*/g, ' ')
            .replace(/音波を表しているアイコン/g, ' ')
            .replace(/音波を表[^ ]*/g, ' ')
            .replace(/\s+/g, ' ')
            .trim();
    }

    // Instagram の通常文字色(--ig-primary-text)を [r, g, b] で返す。取れなければ null。
    // 白/黒テーマの切り替えは CSS 変数側が吸収するため、色を決め打ちしなくて済む。
    function primaryTextRgb() {
        try {
            var v = getComputedStyle(document.documentElement)
                .getPropertyValue('--ig-primary-text');
            if (!v) {
                v = getComputedStyle(document.body)
                    .getPropertyValue('--ig-primary-text');
            }
            var p = (v || '').split(',');
            if (p.length < 3) { return null; }
            var r = parseInt(p[0], 10);
            var g = parseInt(p[1], 10);
            var b = parseInt(p[2], 10);
            if (isNaN(r) || isNaN(g) || isNaN(b)) { return null; }
            return [r, g, b];
        } catch (e) {
            return null;
        }
    }

    // 要素の文字色を "rgb(r, g, b)" のまま返す。取れなければ空文字。
    function textColorOf(el) {
        try {
            return getComputedStyle(el).color || '';
        } catch (e) {
            return '';
        }
    }

    // 要素の太さを数値で返す(太字=700)。取れなければ通常とみなす 400。
    function fontWeightOf(el) {
        try {
            var w = parseInt(getComputedStyle(el).fontWeight, 10);
            return isNaN(w) ? 400 : w;
        } catch (e) {
            return 400;
        }
    }

    // "rgb(12, 16, 20)" や "rgba(...)" を [r, g, b] に分解する。取れなければ null。
    function parseRgb(value) {
        var m = (value || '').match(/rgba?\((\d+),\s*(\d+),\s*(\d+)/);
        if (!m) { return null; }
        return [parseInt(m[1], 10), parseInt(m[2], 10), parseInt(m[3], 10)];
    }

    // 未入力の自分のノートに出る定型文かどうかを、文字の見え方だけで判定する。
    // 本物の本文は通常色で不透明、定型文は薄い色(または半透明)で描かれる。
    // 判定材料が取れないときは false(記録する側)に倒す。
    function isPlaceholderBody(el) {
        try {
            var cs = getComputedStyle(el);
            var op = parseFloat(cs.opacity);
            if (!isNaN(op) && op < 0.9) { return true; }
            var primary = primaryTextRgb();
            if (!primary) { return false; }
            var c = parseRgb(cs.color);
            if (!c) { return false; }
            return !(c[0] === primary[0] && c[1] === primary[1] && c[2] === primary[2]);
        } catch (e) {
            return false;
        }
    }

    // 文字を持つ要素かどうか(親の重複を避けるため)。
    function isLeafText(el) {
        return !(el.querySelector && el.querySelector('span, div, p'));
    }

    function hasBox(el) {
        try {
            var r = el.getBoundingClientRect();
            return !!(r && r.width > 0 && r.height > 0);
        } catch (e) {
            return false;
        }
    }

    // 区切り記号(空白や中黒)かどうか。音楽の文字列と突き合わせる時に無視する。
    function isSepCh(c) {
        return c === ' ' || c === '\t' || c === '\n' || c === '　' ||
            c === '•' || c === '·' || c === '‧' || c === '∙' || c === '・';
    }

    // 本文が音楽の文字列で始まるか(区切り記号を無視して先頭から突き合わせる)。
    // 曲つきノートかどうかの最終判断に使う。
    function bodyStartsWithMusic(body, music) {
        if (!music) { return false; }
        var i = 0, j = 0;
        while (i < body.length && j < music.length) {
            if (body[i] === music[j]) { i++; j++; continue; }
            if (isSepCh(body[i])) { i++; continue; }
            if (isSepCh(music[j])) { j++; continue; }
            return false;
        }
        return j >= music.length;
    }

    /**
     * 会話側の吹き出しから音楽(曲名・アーティスト名)を取り出す。
     *
     * ノート棚(collectInboxNotes)と同じく「太字=曲名」「その後に続く薄い色=アーティスト名」
     * で見分ける。取り出した文字列が本文の先頭に無ければ「曲つきではない」とみなして
     * 空文字を返す(太字の本文などを曲と取り違えないため)。
     * 会話側でもノート棚側でも音楽は独立した項目として保存するため、
     * 同じノートが別々の2件として記録されることはない。
     */
    function musicInBox(box, headEl) {
        try {
            var primary = primaryTextRgb();
            var leaves = box.querySelectorAll('span, div, p');
            var cand = [];
            for (var i = 0; i < leaves.length; i++) {
                var el = leaves[i];
                if (!isLeafText(el) || !hasBox(el)) { continue; }
                // 見出し行(「〜がノートをシェアしました」)は音楽ではない。
                if (headEl && headEl.contains && headEl.contains(el)) { continue; }
                var s = textOf(el);
                if (!s) { continue; }
                var r = el.getBoundingClientRect();
                cand.push({
                    s: s,
                    top: r.top,
                    left: r.left,
                    weight: fontWeightOf(el),
                    color: parseRgb(textColorOf(el)),
                    primary: primary
                });
            }
            if (cand.length === 0) { return ''; }
            cand.sort(function (a, b) { return (a.top - b.top) || (a.left - b.left); });
            // 最初の太字から始め、太字とそれに続く薄い色をつなげた範囲を音楽とする。
            var out = [];
            var started = false;
            for (var k = 0; k < cand.length; k++) {
                var c = cand[k];
                var bold = c.weight >= 600;
                var secondary = !!(c.primary && c.color) &&
                    !(c.color[0] === c.primary[0] &&
                      c.color[1] === c.primary[1] &&
                      c.color[2] === c.primary[2]);
                if (bold) {
                    out.push(c.s);
                    started = true;
                    continue;
                }
                if (started && secondary) {
                    out.push(c.s);
                    continue;
                }
                // ここから先は本文。打ち切る。
                if (started) { break; }
            }
            return out.join(' ').replace(/\s+/g, ' ').trim();
        } catch (e) {
            return '';
        }
    }

    function collectNotes() {
        var out = [];
        try {
            var heads = collectHeads();
            // 「○時間前」などの表示から投稿時刻を逆算する。
            // 履歴画面では記録時刻ではなく「月/日 ●時ごろ」で表示する。
            var now = Date.now();
            function postedAtOf(timeAgo) {
                var delta = -1;
                var m;
                if (/たった今|今|さっき/.test(timeAgo)) { delta = 0; }
                else if ((m = timeAgo.match(/(\d+)\s*分前/))) { delta = parseInt(m[1], 10) * 60000; }
                else if ((m = timeAgo.match(/(\d+)\s*時間前/))) { delta = parseInt(m[1], 10) * 3600000; }
                else if ((m = timeAgo.match(/一昨日/))) { delta = 2 * 86400000; }
                else if ((m = timeAgo.match(/昨日/))) { delta = 1 * 86400000; }
                else if ((m = timeAgo.match(/(\d+)\s*日前/))) { delta = parseInt(m[1], 10) * 86400000; }
                else if ((m = timeAgo.match(/(\d+)\s*週間?前/))) { delta = parseInt(m[1], 10) * 7 * 86400000; }
                else if ((m = timeAgo.match(/(\d+)\s*か?ヶ月?前/))) { delta = parseInt(m[1], 10) * 30 * 86400000; }
                else if ((m = timeAgo.match(/(\d+)\s*年前/))) { delta = parseInt(m[1], 10) * 365 * 86400000; }
                if (delta < 0) { return now; }
                return now - delta;
            }
            for (var h = 0; h < heads.length && h < 20; h++) {
                var headEl = heads[h];
                var box = headEl, node = headEl;
                for (var up = 0; up < 6 && node.parentElement; up++) {
                    node = node.parentElement;
                    try {
                        var r = node.getBoundingClientRect();
                        if (!r || r.height > 400) { break; }
                    } catch (e) { break; }
                    box = node;
                }
                var headerText = textOf(headEl);
                var m = headerText.match(/^(.*?)\s*がノートをシェアしました\s*[•·・]?\s*(.*)$/);
                var author = m ? m[1].trim() : '';
                var timeAgo = m ? m[2].trim() : '';
                var body = textOf(box);
                if (headerText) { body = body.split(headerText).join(' '); }
                body = body
                    .split('メッセージを送信').join(' ')
                    .split('検索').join(' ')
                    // 曲付きノートの音波アイコンの説明文は本文ではないので除く。
                    // 一覧の吹き出しでは「振動しながら高さが変化する3本の垂直バーで
                    // 音波を表しているアイコン」のようにスペース無しで繋がるため、
                    // このパターンも消す。(会話内の「三本」表記も両対応)
                    .replace(/振動しながら[^ ]*アイコン/g, ' ')
                    .replace(/振動しながら[\s\S]*?アイコン/g, ' ')
                    .replace(/三本の垂直バー[^ ]*/g, ' ')
                    .replace(/3本の垂直バー[^ ]*/g, ' ')
                    .replace(/音波を表しているアイコン/g, ' ')
                    .replace(/音波を表[^ ]*/g, ' ')
                    .replace(/\s+/g, ' ')
                    .trim();
                // 曲つきノートは吹き出しの中に「太字の曲名 + 薄い色のアーティスト名」が
                // 混ざっている。ノート棚側と同じ規則で music へ分離して保存する。
                // 分離できたときだけ music を付け、本文には(含めたまま)残す。
                //  表示側は本文の先頭から音楽の文字列を落とすので、
                //  曲名が本文のように二重に見えることは無い。
                // 分離できないときは空文字のままにして棚側とも一致する判定に任せる。
                var music = musicInBox(box, headEl);
                if (music && !bodyStartsWithMusic(body, music)) { music = ''; }
                if (!author || !body) { continue; }
                var postedAt = postedAtOf(timeAgo);
                var dedupeKey = author + '|' + timeAgo + '|' + body.substring(0, 200);
                out.push({
                    author: author,
                    timeAgo: timeAgo,
                    postedAt: postedAt,
                    body: body.substring(0, 5000),
                    music: music.substring(0, 500),
                    dedupeKey: dedupeKey
                });
            }
        } catch (e) {}
        return out;
    }

    function report() {
        try {
            var notes = collectNotes(); try { var ib = collectInboxNotes(); for (var bi = 0; bi < ib.length; bi++) { notes.push(ib[bi]); } } catch (eib) {}
            // 1回の走査で同じノートが重ならないようにするだけ。
            // 表示中のノートは毎回すべて渡し、記録済み判定はアプリ側で行う。
            // (履歴を消去した直後にも、画面上に残っているノートは記録し直される)
            var batch = [];
            var inBatch = {};
            for (var i = 0; i < notes.length; i++) {
                var key = notes[i].dedupeKey;
                if (!key || inBatch[key]) { continue; }
                inBatch[key] = 1;
                batch.push(notes[i]);
            }
            try {
                var ibDbg = {};
                try { ibDbg = window.__iwNotes._lastInbox || {}; } catch (eDbg3) {}
                console.log('[iwNotes] heads scan, notes=' + notes.length +
                    ' sent=' + batch.length +
                    ' bridge=' + (!!window.IwNoteBridge) +
                    ' imgs=' + (ibDbg.imgs || 0) +
                    ' cands=' + (ibDbg.cands || 0) +
                    ' texts=' + (ibDbg.texts || 0) +
                    ' paired=' + (ibDbg.withPair || 0) +
                    ' skipped=' + (ibDbg.skipped || 0) +
                    ' lastSkip=' + (ibDbg.lastSkipped || '') +
                    ' reason=' + (ibDbg.reason || '') +
                    ' firstTop=' + (ibDbg.firstTop || 0) +
                    ' firstW=' + (ibDbg.firstW || 0));
            } catch (e2) {}
            if (batch.length > 0 && window.IwNoteBridge && window.IwNoteBridge.onNotes) {
                window.IwNoteBridge.onNotes(JSON.stringify(batch));
            }
        } catch (e) {}
    }

    // 再注入された場合(SPA 遷移後の onPageFinished など)は、
    // タイマーが既に止まっていても report を動かし直す。
    // これがないと、DM 一覧の表示から時間が経って会話を開いた場合に
    // 検出が動かず、タップしたときだけ拾う形になる。
    function restart() {
        report();
        try {
            if (window.__iwNotes._timer) { clearInterval(window.__iwNotes._timer); }
            var tries = 0;
            window.__iwNotes._timer = setInterval(function () {
                tries++;
                report();
                if (tries >= 15) { clearInterval(window.__iwNotes._timer); }
            }, 2000);
        } catch (e) {}
    }

    window.__iwNotes.report = report;
    window.__iwNotes.restart = restart;

    // DM タブを開いた直後はノートが遅れて描画されるため、
    // 起動直後の report だけでは拾いきれない。タップ不要で保存できるよう
    // 一定時間は繰り返し確認し、見つかり次第 Bridge へ渡す。
    // (タップ操作は不要。開いただけで記録される)
    restart();
    try {
        if (!window.__iwNotes._observed) {
            window.__iwNotes._observed = true;
            var mo = new MutationObserver(function () {
                if (window.__iwNotes._pending) { return; }
                window.__iwNotes._pending = true;
                setTimeout(function () {
                    window.__iwNotes._pending = false;
                    report();
                }, 1200);
            });
            mo.observe(document.body, { childList: true, subtree: true });
        }
    } catch (e) {}
})();
""".trimIndent()
}

