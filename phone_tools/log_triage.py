#!/usr/bin/env python3
"""What a run's log says: the crash's signature, the last errors, and which log holds the backtrace.

The host renames the log when it starts, so log.txt is the run that is going on (or the last one)
and log.prev.txt is the one before it. A crash's backtrace is in the log of the run that crashed,
which is why a crash seen after a restart is in log.prev.txt.

    python3 $NX2A_REPO/tools/log_triage.py --port ../ports/Smbw-data
    python3 $NX2A_REPO/tools/log_triage.py --port ../ports/Smbw-data --lines 40
"""
import argparse
import re
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from nx2a_common import emit, fail, size_text, table  # noqa: E402

# The lines that mean something went wrong. The first group is a crash; the second is the host
# saying a thing is not right; the third is an ordinary error the game printed.
CRASH = [
    (re.compile(r'CRASH'), 'crash'),
    (re.compile(r'\bSIG(SEGV|ABRT|BUS|FPE|ILL|TRAP)\b'), 'signal'),
    (re.compile(r'backtrace|stack trace|Stack trace'), 'backtrace'),
    (re.compile(r'fatal error|FATAL|panic|abort'), 'fatal'),
    (re.compile(r'segmentation fault|SIGSEGV'), 'signal'),
    (re.compile(r'\bassert\b|assertion failed'), 'assert'),
]
RED = re.compile(r'\[RED\]')
ERROR = re.compile(r'\b(error|failed|failure|cannot|unable to|denied|invalid)\b', re.I)
# The host's own lines: [dm] is the host, [vk] the Vulkan backend, [perf] the frame timer.
HOST = re.compile(r'^\[(dm|vk|perf|movie|lan)\]')


def read_log(path):
    """A log's lines (the file may be big: only the tail is kept)."""
    try:
        with open(path, 'r', encoding='utf-8', errors='replace') as f:
            return f.read().splitlines()
    except OSError:
        return None


def scan(lines, limit=20):
    """(crash lines, red lines, error lines) in a log."""
    crashes, reds, errors = [], [], []
    for number, line in enumerate(lines, 1):
        for pattern, kind in CRASH:
            if pattern.search(line):
                crashes.append((number, kind, line.strip()))
                break
        if RED.search(line):
            reds.append((number, line.strip()))
        elif ERROR.search(line) and not HOST.match(line.strip()):
            errors.append((number, line.strip()))
    if limit is None:
        return crashes, reds, errors
    return crashes[-limit:], reds[-limit:], errors[-limit:]


def tail(lines, count):
    """The last lines of a log, the ones that matter when nothing else says more."""
    return [(number, line.strip()) for number, line in list(enumerate(lines, 1))[-count:]]


def context_summary(logs, verdict, max_chars=4000):
    """A bounded prompt-sized summary; never hand the model the complete log."""
    parts = [verdict]
    for log in logs:
        if not log.get('there'):
            continue
        parts.append(f"{log['name']}: {log['lines']} lines, "
                     f"{log['crash_count']} crash, {log['red_count']} [RED], "
                     f"{log['error_count']} error matches")
        for item in log['crashes']:
            parts.append(f"{log['name']}:{item['line']} [{item['kind']}] {item['text']}")
        for item in log['red']:
            parts.append(f"{log['name']}:{item['line']} [RED] {item['text']}")
        for item in log['errors'][-5:]:
            parts.append(f"{log['name']}:{item['line']} [error] {item['text']}")
    return '\n'.join(parts)[:max_chars]


def triage(folder, lines=15, max_chars=4000):
    """Return structured, bounded evidence from a data pack's runtime logs."""
    logs = []
    for name in ('log.txt', 'log.prev.txt'):
        path = folder / name
        if not path.is_file():
            logs.append({'name': name, 'path': str(path), 'there': False})
            continue
        raw = read_log(path)
        crashes, reds, errors = scan(raw)
        logs.append({
            'name': name, 'path': str(path), 'there': True,
            'bytes': path.stat().st_size, 'lines': len(raw),
            'crash_count': sum(1 for line in raw if any(pattern.search(line) for pattern, _ in CRASH)),
            'red_count': sum(1 for line in raw if RED.search(line)),
            'error_count': sum(1 for line in raw if ERROR.search(line) and not HOST.match(line.strip())),
            'entries_truncated': any(count > 20 for count in (
                sum(1 for line in raw if any(pattern.search(line) for pattern, _ in CRASH)),
                sum(1 for line in raw if RED.search(line)),
                sum(1 for line in raw if ERROR.search(line) and not HOST.match(line.strip())),
            )),
            'crashes': [{'line': n, 'kind': k, 'text': t} for n, k, t in crashes],
            'red': [{'line': n, 'text': t} for n, t in reds],
            'errors': [{'line': n, 'text': t} for n, t in errors],
            'tail': [{'line': n, 'text': t} for n, t in tail(raw, lines)],
        })

    with_crash = [log for log in logs if log.get('crash_count')]
    if with_crash:
        where = with_crash[0]['name']
        verdict = f'the crash is in {where}'
        if where == 'log.prev.txt':
            verdict += ' (the run before the last one: the game was started again after it crashed)'
        elif where == 'log.txt':
            verdict += ' (the run that is going on, or the last one)'
    elif any(log.get('there') for log in logs):
        verdict = 'no crash signature in either log'
    else:
        verdict = 'there is no log in this data pack yet'
    return {'port': str(folder), 'verdict': verdict, 'logs': logs,
            'context': context_summary(logs, verdict, max_chars)}


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('--port', default='', help="the data pack's folder (the one with log.txt)")
    parser.add_argument('--lines', type=int, default=15, help='how many of the last lines to show (default 15)')
    parser.add_argument('--max-chars', type=int, default=4000,
                        help='maximum characters in the model-facing summary (default 4000)')
    parser.add_argument('--summary', action='store_true',
                        help='print only the bounded model-facing summary')
    parser.add_argument('--json', action='store_true', help='print the result as JSON')
    args = parser.parse_args()

    folder = Path(args.port) if args.port else None
    if folder is None:
        fail('give the data pack\'s folder (--port)')
    if not folder.is_dir():
        fail(f'no data pack at {folder}')

    result = triage(folder, args.lines, args.max_chars)
    logs = result['logs']
    verdict = result['verdict']

    text = f'{folder}\n\n{verdict}\n'
    for log in logs:
        if not log.get('there'):
            text += f'\n{log["name"]}: (not there)\n'
            continue
        text += (f'\n{log["name"]}: {size_text(log["bytes"])}, {log["lines"]} lines, '
                 f'{log["crash_count"]} crash line(s), {log["red_count"]} [RED] line(s), '
                 f'{log["error_count"]} error match(es)\n')
        if log['entries_truncated']:
            text += '(showing latest 20 crash/[RED]/error entries)\n'
        if log['crashes']:
            text += '\n' + table([(c['line'], c['kind'], c['text']) for c in log['crashes']],
                                 ('line', 'kind', 'text')) + '\n'
        if log['red']:
            text += '\n[RED] lines:\n' + table([(c['line'], c['text']) for c in log['red']], ('line', 'text')) + '\n'
        if log['errors']:
            text += '\nlast errors:\n' + table([(c['line'], c['text']) for c in log['errors'][-args.lines:]],
                                                ('line', 'text')) + '\n'
        text += f'\nlast {args.lines} lines:\n' + table([(c['line'], c['text']) for c in log['tail']],
                                                        ('line', 'text')) + '\n'

    if args.summary:
        if args.json:
            emit(args, {'verdict': verdict, 'context': result['context']}, result['context'])
        else:
            print(result['context'])
        return 0
    result['text'] = text
    emit(args, result, text)
    return 0


if __name__ == '__main__':
    sys.exit(main())
