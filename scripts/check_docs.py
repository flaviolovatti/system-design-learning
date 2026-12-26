#!/usr/bin/env python3
"""Confere se as páginas de docs/ estão em dia com o código e entre si.

Uso, a partir da raiz do repositório:

    python3 scripts/check_docs.py          # conferências estáticas
    python3 scripts/check_docs.py --run    # também compila e compara as saídas das demos
    python3 scripts/check_docs.py --siblings   # também confere os links para os outros quatro cadernos e para a
                                               # trilha (flaviolovatti.github.io), se estiverem clonados ao lado deste

Uma referência a um exemplo de outro caderno escrita só em texto, sem link, é erro.
Com --siblings, o link para um exemplo de outro caderno deve dizer "Título do Launcher (repo, NN)"; senão, é aviso.
Erros fazem o script terminar com código 1. Avisos só são listados.
O mesmo arquivo serve aos cinco cadernos (design-pattern-learning, software-architecture-learning,
system-design-learning, api-design-learning e security-learning): a configuração é escolhida pelo pacote do Launcher.
"""
import glob
import html
import os
import re
import shutil
import subprocess
import sys
import tempfile
import unicodedata

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if '--root' in sys.argv:
    ROOT = os.path.abspath(sys.argv[sys.argv.index('--root') + 1])
DOCS = os.path.join(ROOT, 'docs')
SRC = os.path.join(ROOT, 'src', 'main', 'java')

# Cinco cadernos: design-pattern-learning, software-architecture-learning, system-design-learning, api-design-learning e security-learning.
# nav:      "all" = cada página lista todos os exemplos, na ordem do Launcher; "dir" = só os do próprio grupo.
# index:    "filter" = itens <li data-g> com botões de filtro e contagens; "cards" = cartões por seção.
# caderno:  as páginas usam docs/assets/caderno.css.
# volatile: demos cuja saída muda a cada execução (medem tempo ou memória de verdade).
CONFIG = {
    'security': dict(nav='all', index='cards', caderno=True, volatile=set()),
    'designpatterns': dict(nav='all', index='filter', caderno=True, volatile={'02', '03', '09', '12', '16'}),
    'softwarearchitecture': dict(nav='all', index='cards', caderno=True, volatile=set()),
    'systemdesign': dict(nav='dir', index='filter', caderno=False, volatile={'31'}),
    'apidesign': dict(nav='all', index='cards', caderno=True, volatile=set()),
}

errors, warnings = [], []


def rel(path):
    return os.path.relpath(path, ROOT)


def err(where, msg):
    errors.append('%s: %s' % (where, msg))


def warn(where, msg):
    warnings.append('%s: %s' % (where, msg))


def read(path):
    with open(path, encoding='utf-8') as f:
        return f.read()


def text_of(fragment):
    return html.unescape(re.sub(r'<[^>]+>', '', fragment))


def lines_of(s):
    return [l.rstrip() for l in s.split('\n')]


def stripped(s):
    return [l.strip() for l in s.split('\n') if l.strip()]


def fold(s):
    s = unicodedata.normalize('NFKD', s.lower())
    return ''.join(c for c in s if not unicodedata.combining(c))


# ---------------------------------------------------------------- Launcher

ENTRY = re.compile(r'new Example\(\s*"([^"]+)",\s*"([^"]+)",\s*"((?:[^"\\]|\\.)*)",\s*"([^"]+)",\s*(\w+)::main\s*\)')


def parse_examples(launcher_text):
    return [dict(num=m.group(1), id=m.group(2), title=re.sub(r'\\(.)', r'\1', m.group(3)), doc=m.group(4), demo=m.group(5))
            for m in ENTRY.finditer(launcher_text)]


def load_launcher():
    paths = glob.glob(os.path.join(SRC, '*', 'Launcher.java'))
    if len(paths) != 1:
        sys.exit('Launcher.java não encontrado em src/main/java/<pacote>/')
    path = paths[0]
    t = read(path)
    package = re.search(r'^package ([\w.]+);', t, re.M).group(1)
    if package not in CONFIG:
        sys.exit('pacote sem configuração: ' + package)
    examples = parse_examples(t)
    if len(examples) != t.count('new Example('):
        err(rel(path), 'há entradas "new Example(" que o checador não conseguiu ler')
    imports = dict((m.group(2), m.group(1)) for m in re.finditer(r'^import ([\w.]+)\.(\w+);', t, re.M))
    for e in examples:
        pkg = imports.get(e['demo'], package)
        e['pkgdir'] = os.path.join(SRC, *pkg.split('.'))
    return package, path, examples


def check_launcher(lpath, examples):
    seen_num, seen_id = {}, {}
    for e in examples:
        where = rel(lpath) + ' [' + e['num'] + ']'
        if e['num'] in seen_num:
            err(where, 'número repetido')
        if e['id'] in seen_id:
            err(where, 'id repetido: ' + e['id'])
        seen_num[e['num']] = seen_id[e['id']] = True
        page = os.path.join(DOCS, e['doc'])
        if not os.path.isfile(page):
            err(where, 'página não existe: docs/' + e['doc'])
        elif not os.path.basename(e['doc']).startswith(e['num'] + '-'):
            err(where, 'o arquivo docs/%s não começa com o número %s' % (e['doc'], e['num']))
        if not os.path.isdir(e['pkgdir']):
            err(where, 'pacote da demo não encontrado: ' + rel(e['pkgdir']))
    listed = set(e['doc'] for e in examples)
    for page in sorted(glob.glob(os.path.join(DOCS, '*', '*.html'))):
        if os.path.relpath(page, DOCS) not in listed:
            err(rel(page), 'página sem entrada no Launcher')


# ---------------------------------------------------------------- páginas

def nav_targets(page, t):
    m = re.search(r'<nav class="series".*?</nav>', t, re.S)
    if not m:
        return None, None
    nav = m.group(0)
    base = os.path.dirname(page)
    items = []
    for a in re.finditer(r'<a href="([^"]+)"([^>]*)>(.*?)</a>', nav, re.S):
        target = os.path.relpath(os.path.normpath(os.path.join(base, a.group(1).split('#')[0])), DOCS)
        if target != 'index.html':
            items.append((target, 'aria-current="page"' in a.group(2), text_of(a.group(3)).strip()))
    return items, nav


def check_pages(cfg, examples):
    order = [e['doc'] for e in examples]
    for e in examples:
        page = os.path.join(DOCS, e['doc'])
        if not os.path.isfile(page):
            continue
        where = rel(page)
        t = read(page)
        items, nav = nav_targets(page, t)
        if items is None:
            err(where, 'sem <nav class="series">')
        else:
            targets = [x for x, _, _ in items]
            current = [x for x, cur, _ in items if cur]
            nums = dict((ex['doc'], ex['num']) for ex in examples)
            for target, _, label in items:
                if target in nums and not re.match(r'%s(?!\d)' % re.escape(nums[target]), label):
                    err(where, 'navegação: o link para %s diz "%s", o número é %s' % (target, label, nums[target]))
            if cfg['nav'] == 'all':
                if targets != order:
                    missing = [d for d in order if d not in targets]
                    extra = [d for d in targets if d not in order]
                    detail = []
                    if missing:
                        detail.append('faltam ' + ', '.join(missing[:4]) + ('…' if len(missing) > 4 else ''))
                    if extra:
                        detail.append('sobram ' + ', '.join(extra[:4]))
                    dup = sorted(set(d for d in targets if targets.count(d) > 1))
                    if dup:
                        detail.append('repetidos ' + ', '.join(dup))
                    if not detail:
                        i = next(i for i, (a, b) in enumerate(zip(order, targets)) if a != b)
                        detail.append('fora da ordem do Launcher a partir de ' + targets[i])
                    err(where, 'navegação: ' + '; '.join(detail))
            else:
                group = sorted(os.path.relpath(p, DOCS) for p in glob.glob(os.path.join(os.path.dirname(page), '*.html')))
                if sorted(targets) != group:
                    missing = [d for d in group if d not in targets]
                    extra = [d for d in targets if d not in group]
                    err(where, 'navegação do grupo: ' + '; '.join(
                        (['faltam ' + ', '.join(missing)] if missing else []) + (['sobram ' + ', '.join(extra)] if extra else [])))
            if current != [e['doc']]:
                err(where, 'aria-current="page" deveria marcar só a própria página (marca: %s)' % (', '.join(current) or 'nenhuma'))
        header = re.search(r'<header.*?</header>', t, re.S)
        eyebrow = re.search(r'<span class="eyebrow">(.*?)</span>', header.group(0) if header else t, re.S)
        if not eyebrow or not re.search(r'(?<!\d)%s(?!\d)' % re.escape(e['num']), text_of(eyebrow.group(1))):
            err(where, 'o eyebrow do cabeçalho não traz o número %s' % e['num'])
        if not re.search(r'<h1[^>]*>.*?</h1>', t, re.S):
            err(where, 'sem <h1>')
        if cfg['caderno']:
            if 'assets/caderno.css' not in t:
                warn(where, 'não carrega assets/caderno.css')
            if '--accent' in t and 'data-theme="dark"' not in t:
                warn(where, 'define tokens de cor sem a variante [data-theme="dark"]')
        visible = re.sub(r'<(script|style|pre|code)\b.*?</\1>', ' ', t, flags=re.S)
        visible = re.sub(r'<[^>]+>', ' ', visible)
        ticks = [m.group(0).strip() for m in re.finditer(r'.{0,30}`[^`]{0,40}`?', visible.replace('\n', ' '))]
        if ticks:
            warn(where, '%d crase(s) solta(s) no texto (use <code>), ex.: %s' % (len(ticks), ticks[0]))


def check_links():
    pages = glob.glob(os.path.join(DOCS, '*.html')) + glob.glob(os.path.join(DOCS, '*', '*.html'))
    for page in sorted(pages):
        t = read(page)
        for m in re.finditer(r'\b(?:href|src)="([^"]+)"', t):
            url = m.group(1)
            if re.match(r'^(?:[a-z][a-z0-9+.-]*:|#|//)', url, re.I):
                continue
            target = os.path.normpath(os.path.join(os.path.dirname(page), url.split('#')[0].split('?')[0]))
            if not os.path.exists(target):
                err(rel(page), 'link quebrado: ' + url)


PAGES = 'https://flaviolovatti.github.io/'
REPOS = ('design-pattern-learning', 'software-architecture-learning', 'system-design-learning', 'api-design-learning', 'security-learning')
TRAIL = 'flaviolovatti.github.io'


def find_sibling(name):
    home = os.path.expanduser('~')
    for base in (os.path.dirname(ROOT), os.path.dirname(os.path.dirname(ROOT)), home):
        for cand in (os.path.join(base, name), os.path.join(base, name, name)):
            if os.path.isfile(os.path.join(cand, 'docs', 'index.html')):
                return cand
    return None


def check_sibling_links():
    pages = glob.glob(os.path.join(DOCS, '*.html')) + glob.glob(os.path.join(DOCS, '*', '*.html'))
    found = {}
    for page in sorted(pages):
        for m in re.finditer(r'href="%s([\w-]+)/([^"#?]*)' % re.escape(PAGES), read(page)):
            repo, path = m.group(1), m.group(2) or 'index.html'
            if repo not in REPOS:
                err(rel(page), 'link para um caderno desconhecido: ' + repo)
                continue
            if repo not in found:
                found[repo] = find_sibling(repo)
                if not found[repo]:
                    warn('--siblings', '%s não encontrado ao lado deste repositório; links para ele não conferidos' % repo)
            if found[repo] and not os.path.isfile(os.path.join(found[repo], 'docs', path)):
                err(rel(page), 'link quebrado para %s: %s' % (repo, path))
        check_sibling_labels(page, found)
        # a trilha dos cadernos mora na raiz do site, num repositório próprio (sem docs/)
        for m in re.finditer(r'href="%s([^"#?]*)"' % re.escape(PAGES), read(page)):
            path = m.group(1) or 'index.html'
            if '/' in path:
                continue
            if 'trail' not in found:
                found['trail'] = next((c for c in (os.path.join(b, TRAIL) for b in (os.path.dirname(ROOT),
                                       os.path.dirname(os.path.dirname(ROOT)), os.path.expanduser('~')))
                                       if os.path.isfile(os.path.join(c, 'index.html'))), None)
                if not found['trail']:
                    warn('--siblings', '%s não encontrado ao lado deste repositório; links para a trilha não conferidos' % TRAIL)
            if found['trail'] and not os.path.isfile(os.path.join(found['trail'], path)):
                err(rel(page), 'link quebrado para a trilha: ' + path)


SIBLING_TITLES = {}


def sibling_titles(repo, base):
    """doc -> (número, título) a partir do Launcher do caderno vizinho."""
    if repo not in SIBLING_TITLES:
        paths = glob.glob(os.path.join(base, 'src', 'main', 'java', '*', 'Launcher.java'))
        SIBLING_TITLES[repo] = dict((e['doc'], (e['num'], e['title'])) for e in parse_examples(read(paths[0]))) if len(paths) == 1 else {}
    return SIBLING_TITLES[repo]


def check_sibling_labels(page, found):
    """O link para um exemplo de outro caderno diz "Título do Launcher (repo, NN)"."""
    for m in re.finditer(r'<a href="%s([\w-]+)/([^"#?]+)[^"]*"[^>]*>(.*?)</a>' % re.escape(PAGES), read(page), re.S):
        repo, path = m.group(1), m.group(2)
        if not found.get(repo) or os.path.realpath(found[repo]) == os.path.realpath(ROOT):
            continue
        entry = sibling_titles(repo, found[repo]).get(path)
        if not entry:
            continue
        label = re.sub(r'\s+', ' ', text_of(m.group(3))).strip()
        want = '%s (%s, %s)' % (entry[1], repo, entry[0])
        if label != want:
            warn(rel(page), 'rótulo do link para %s/%s: "%s"; o padrão é "%s"' % (repo, path, label, want))


# Como cada caderno se refere aos outros quando escreve o nome por extenso.
OTHER_NAMES = {
    'security-learning': r'security-learning|caderno de seguran(?:ça|ca)',
    'design-pattern-learning': r'design-pattern-learning|caderno de (?:design )?patterns',
    'software-architecture-learning': r'software-architecture-learning|caderno de arquitetura',
    'system-design-learning': r'system-design-learning|(?:caderno de )?system design',
    'api-design-learning': r'api-design-learning|caderno de (?:design de )?api',
}
SELF_REPO = {'designpatterns': 'design-pattern-learning', 'softwarearchitecture': 'software-architecture-learning',
             'systemdesign': 'system-design-learning', 'apidesign': 'api-design-learning', 'security': 'security-learning'}


def check_text_references(package):
    """Referência a um exemplo de outro caderno escrita só em texto ("exemplo 14 do system design"), sem link."""
    names = '|'.join(v for k, v in OTHER_NAMES.items() if k != SELF_REPO[package])
    num = r'\d{2,3}(?:\s*(?:,|e)\s*\d{2,3})*'
    pat = re.compile(r'\b%s\s+d[oa]s?\s+(?:%s)\b|\((?:%s),\s*(?:exemplo\s+)?\d{2,3}\)' % (num, names, names), re.I)
    pages = glob.glob(os.path.join(DOCS, '*.html')) + glob.glob(os.path.join(DOCS, '*', '*.html'))
    for page in sorted(pages):
        t = re.sub(r'<(script|style|pre|nav|a)\b.*?</\1>', ' ', read(page), flags=re.S)
        found = [re.sub(r'\s+', ' ', m.group(0)) for m in pat.finditer(text_of(t))]
        if found:
            err(rel(page), '%d referência(s) a outro caderno só em texto, sem link, ex.: "%s"' % (len(found), found[0]))


def check_neighbors(examples):
    by_num = dict((e['num'], e) for e in examples)
    stop = {'para', 'com', 'como', 'uma', 'dos', 'das', 'and', 'the', 'por', 'sem', 'entre'}
    for e in examples:
        page = os.path.join(DOCS, e['doc'])
        if not os.path.isfile(page):
            continue
        t = read(page)
        for sec in re.finditer(r'<section[^>]*aria-labelledby="(?:near-h|nb-h)".*?</section>', t, re.S):
            for m in re.finditer(r'<td>(?:<a [^>]*>)?([^<]{2,80}?) \((\d{2,3})\)(?:</a>)?</td>', sec.group(0)):
                name, num = html.unescape(m.group(1)).strip(), m.group(2)
                other = by_num.get(num)
                if not other:
                    warn(rel(page), 'vizinho "%s (%s)": não há exemplo %s neste caderno' % (name, num, num))
                    continue
                a = set(w for w in re.findall(r'\w{3,}', fold(name)) if w not in stop)
                b = set(w for w in re.findall(r'\w{3,}', fold(other['title'] + ' ' + other['id'].replace('-', ' '))) if w not in stop)
                if a and b and not (a & b):
                    warn(rel(page), 'vizinho "%s (%s)": o %s é "%s"' % (name, num, num, other['title']))


# ---------------------------------------------------------------- índice e README

def check_index(cfg, examples):
    path = os.path.join(DOCS, 'index.html')
    if not os.path.isfile(path):
        err('docs/index.html', 'não existe')
        return
    t = read(path)
    where = 'docs/index.html'
    if cfg['index'] == 'filter':
        items = re.findall(r'<li data-g="([^"]*)"><a class="item g-\1" href="([^"]+)">.*?<span class="num">([^<]+)</span>', t, re.S)
        hrefs = [h for _, h, _ in items]
        for e in examples:
            n = hrefs.count(e['doc'])
            if n != 1:
                err(where, 'docs/%s aparece %d vezes no índice' % (e['doc'], n))
        for g, h, num in items:
            match = [e for e in examples if e['doc'] == h]
            if match and match[0]['num'] != num.strip():
                err(where, '%s com número %s no índice, %s no Launcher' % (h, num.strip(), match[0]['num']))
            if not match:
                err(where, 'item aponta para página fora do Launcher: ' + h)
        total = re.search(r'data-g=""[^>]*>Todos <span class="n">(\d+)</span>', t)
        if not total or int(total.group(1)) != len(examples):
            err(where, 'botão "Todos" com %s, o Launcher tem %d' % (total.group(1) if total else '?', len(examples)))
        count = re.search(r'id="count"[^>]*>(\d+) exemplos<', t)
        if count and int(count.group(1)) != len(examples):
            err(where, 'contador "%s exemplos", o Launcher tem %d' % (count.group(1), len(examples)))
        groups = {}
        for g, _, _ in items:
            groups[g] = groups.get(g, 0) + 1
        buttons = dict((g, int(n)) for g, n in re.findall(r'data-g="([^"]+)"[^>]*>[^<]*<span class="n">(\d+)</span>', t))
        for g, n in sorted(groups.items()):
            if g not in buttons:
                err(where, 'grupo "%s" sem botão de filtro' % g)
            elif buttons[g] != n:
                err(where, 'botão do grupo "%s" diz %d, há %d itens' % (g, buttons[g], n))
            if not re.search(r'\.g-%s\s*\{' % re.escape(g), t):
                err(where, 'grupo "%s" sem cor (.g-%s)' % (g, g))
        for g in buttons:
            if g not in groups:
                err(where, 'botão do grupo "%s" sem itens' % g)
    else:
        cards = re.findall(r'<a class="idx-card" href="([^"]+)"><span class="eyebrow">([^<]+)</span>', t)
        hrefs = [h for h, _ in cards]
        for e in examples:
            n = hrefs.count(e['doc'])
            if n != 1:
                err(where, 'docs/%s aparece %d vezes no índice' % (e['doc'], n))
        for h, num in cards:
            match = [e for e in examples if e['doc'] == h]
            if not match:
                err(where, 'cartão aponta para página fora do Launcher: ' + h)
            elif match[0]['num'] != num.strip():
                err(where, '%s com número %s no índice, %s no Launcher' % (h, num.strip(), match[0]['num']))


def check_readme(examples):
    path = os.path.join(ROOT, 'README.md')
    t = read(path)
    rows = dict((m.group(1), m.group(0)) for m in re.finditer(r'^\|\s*(\d+)\s*\|.*$', t, re.M))
    for e in examples:
        row = rows.get(e['num'])
        if not row:
            err('README.md', 'sem linha para o exemplo %s' % e['num'])
        elif 'docs/' + e['doc'] not in row:
            err('README.md', 'a linha do %s não aponta para docs/%s' % (e['num'], e['doc']))
    for num in rows:
        if num not in set(e['num'] for e in examples):
            err('README.md', 'linha %s sem exemplo no Launcher' % num)


# ---------------------------------------------------------------- código e saída

REGION = re.compile(r'// <region ([\w-]+)>\n(.*?)\n[ \t]*// </region>', re.S)


def check_regions(examples):
    for e in examples:
        page = os.path.join(DOCS, e['doc'])
        if not os.path.isfile(page) or not os.path.isdir(e['pkgdir']):
            continue
        sources = {}
        for p in glob.glob(os.path.join(e['pkgdir'], '**', '*.java'), recursive=True):
            sources.setdefault(os.path.basename(p), []).append(p)
        t = read(page)
        for m in re.finditer(r'class="file-tag">([^<]*)</span>\s*<pre><code>(.*?)</code></pre>', t, re.S):
            name = re.search(r'(\w+\.java)', m.group(1))
            if not name or name.group(1) not in sources:
                continue
            regions = [r.group(2) for p in sources[name.group(1)] for r in REGION.finditer(read(p))]
            if not regions:
                continue
            block = stripped(text_of(m.group(2)))
            if not any(stripped(r) == block for r in regions):
                best = max(regions, key=lambda r: len(set(stripped(r)) & set(block)))
                diff = [l for l in block if l not in stripped(best)][:2]
                err(rel(page), 'o bloco %s não bate com nenhuma região do arquivo (ex.: "%s")' % (
                    name.group(1), diff[0][:70] if diff else 'linhas faltando ou fora de ordem'))


def compile_classes():
    out = tempfile.mkdtemp(prefix='check-docs-')
    files = glob.glob(os.path.join(SRC, '**', '*.java'), recursive=True)
    lst = os.path.join(out, 'files.txt')
    with open(lst, 'w') as f:
        f.write('\n'.join(files))
    r = subprocess.run(['javac', '-nowarn', '-encoding', 'UTF-8', '-d', os.path.join(out, 'classes'), '@' + lst],
                       capture_output=True, text=True)
    if r.returncode != 0:
        shutil.rmtree(out)
        sys.exit('javac falhou:\n' + r.stderr[-2000:])
    return out


def contiguous(block, output):
    n = len(block)
    return any(output[i:i + n] == block for i in range(len(output) - n + 1))


def check_outputs(cfg, package, examples):
    out = compile_classes()
    try:
        for e in examples:
            page = os.path.join(DOCS, e['doc'])
            if not os.path.isfile(page):
                continue
            t = read(page)
            blocks = [m.group(1) for m in re.finditer(r'Saída real[^<]*</p>\s*<pre class="where">(.*?)</pre>', t, re.S)]
            blocks += [m.group(1) for m in re.finditer(r'<pre class="where" data-p="[^"]*"[^>]*>(.*?)</pre>', t, re.S)]
            if not blocks:
                continue
            if e['num'] in cfg['volatile']:
                warn(rel(page), 'saída não comparada: a demo mede tempo ou memória de verdade')
                continue
            r = subprocess.run(['java', '-cp', os.path.join(out, 'classes'), package + '.Launcher', e['num']],
                               capture_output=True, text=True, timeout=300, cwd=ROOT, env=dict(os.environ, LC_ALL='C.UTF-8'))
            if r.returncode != 0:
                err(rel(page), 'a demo %s terminou com erro: %s' % (e['num'], (r.stderr.strip().split('\n') or [''])[0][:120]))
                continue
            output = lines_of(r.stdout)
            for b in blocks:
                block = lines_of(text_of(b))
                while block and not block[-1].strip():
                    block.pop()
                if block and block[-1].strip() == '…':      # trecho cortado de propósito
                    block.pop()
                if not contiguous(block, output):
                    first = next((l for l in block if l.strip() and l not in output), block[0] if block else '')
                    err(rel(page), 'a saída mostrada não bate com a demo (ex.: "%s")' % first.strip()[:70])
    finally:
        shutil.rmtree(out)


def main():
    run = '--run' in sys.argv[1:]
    package, lpath, examples = load_launcher()
    cfg = CONFIG[package]
    check_launcher(lpath, examples)
    check_pages(cfg, examples)
    check_links()
    check_index(cfg, examples)
    check_readme(examples)
    check_regions(examples)
    check_neighbors(examples)
    check_text_references(package)
    if '--siblings' in sys.argv[1:]:
        check_sibling_links()
    if run:
        check_outputs(cfg, package, examples)
    for w in warnings:
        print('aviso  ' + w)
    for e in errors:
        print('ERRO   ' + e)
    print('%d exemplos conferidos%s: %d erros, %d avisos' % (
        len(examples), ' (com as saídas das demos)' if run else '', len(errors), len(warnings)))
    sys.exit(1 if errors else 0)


if __name__ == '__main__':
    main()
