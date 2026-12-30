#!/usr/bin/env python3
"""Generate ignored build config from GitHub Secrets without printing credentials."""
import base64
import json
import os
import re
import sys

OUT_PATH = os.path.join('app', 'src', 'main', 'assets', 'web', 'config.json')
CUSTOM_ORIGINS = {
    'sl1': 'https://flash-agent.alisport1384.workers.dev',
    'sl2': 'https://aaicl-flash.pages.dev',
    'sl3': 'https://flash-agent.mkm-agent.workers.dev',
}
CUSTOM_PATH = re.compile(r'^/api/v1/[A-Za-z0-9_-]{64}/chat$')


def parse_custom_models(raw):
    raw = (raw or '').strip()
    if not raw:
        return []
    if not raw.startswith('{') and not raw.startswith('['):
        raw = base64.b64decode(raw).decode('utf-8')
    data = json.loads(raw)
    entries = data.get('models', []) if isinstance(data, dict) else data if isinstance(data, list) else []
    result = []
    for entry in entries:
        if not isinstance(entry, dict):
            continue
        label = str(entry.get('label') or '')
        origin = str(entry.get('origin') or entry.get('url') or '').rstrip('/')
        path = str(entry.get('path') or '')
        key = str(entry.get('key') or '').strip()
        protocol = str(entry.get('protocol') or 'legacy')
        model_id = str(entry.get('modelId') or entry.get('model_id') or '').strip()
        if (label not in CUSTOM_ORIGINS or CUSTOM_ORIGINS[label] != origin or
                protocol != 'legacy' or not key or model_id or not CUSTOM_PATH.fullmatch(path)):
            raise ValueError('MODEL_CONFIG contains an invalid sl1/sl2/sl3 entry')
        result.append({'label': label, 'origin': origin, 'path': path,
                       'key': key, 'protocol': 'legacy'})
    labels = {m['label'] for m in result}
    origins = {m['origin'] for m in result}
    if result and (len(result) != 3 or labels != set(CUSTOM_ORIGINS) or len(origins) != 3):
        raise ValueError('MODEL_CONFIG must contain exactly sl1, sl2 and sl3')
    result.sort(key=lambda model: model['label'])
    return result


def main():
    tavily = os.environ.get('TAVILY_API_KEY', '').strip()
    try:
        custom = parse_custom_models(os.environ.get('MODEL_CONFIG', ''))
    except Exception as exc:
        print('inject_config: MODEL_CONFIG invalid (' + type(exc).__name__ + ')', file=sys.stderr)
        sys.exit(1)
    bash_runners = []
    try:
        raw_runners = os.environ.get('BASH_RUNNERS', '').strip()
        if raw_runners:
            parsed = json.loads(raw_runners)
            if isinstance(parsed, dict):
                parsed = [parsed]
            if isinstance(parsed, list):
                for entry in parsed:
                    if not isinstance(entry, dict):
                        continue
                    url = str(entry.get('url') or '').rstrip('/')
                    if not url.startswith('https://'):
                        raise ValueError('BASH_RUNNERS entries require https:// URLs')
                    bash_runners.append({
                        'id': str(entry.get('id') or ('runner-' + str(len(bash_runners) + 1))),
                        'url': url,
                        'authHeader': 'X-API-Key' if entry.get('authHeader') == 'X-API-Key' else 'Authorization',
                        'key': str(entry.get('key') or '').strip(),
                        'format': str(entry.get('format') or 'json-code'),
                        'note': str(entry.get('note') or ''),
                    })
    except Exception as exc:
        print('inject_config: BASH_RUNNERS invalid (' + type(exc).__name__ + ')', file=sys.stderr)
        sys.exit(1)
    single_url = os.environ.get('BASH_RUNNER_URL', '').strip().rstrip('/')
    single_key = os.environ.get('BASH_RUNNER_KEY', '').strip()
    if single_url:
        if not single_url.startswith('https://'):
            print('inject_config: BASH_RUNNER_URL requires https://', file=sys.stderr)
            sys.exit(1)
        if not any(r['url'] == single_url for r in bash_runners):
            bash_runners.insert(0, {
                'id': 'configured-bash-runner',
                'url': single_url,
                'authHeader': 'Authorization',
                'key': single_key,
                'format': 'json-code',
                'note': 'Build-time configured Bash sandbox',
            })
    payload = {
        'format': 'fmodel-config-1',
        'models': [],
        'customModels': custom,
        'search': {
            'edgeUrl': 'https://edgesearch-test-23568913.qwen-rag.workers.dev/api/v1/search',
            'tavilyKey': tavily,
        },
        'bash': {
            'enabled': os.environ.get('BASH_ENABLED', '1').strip() != '0',
            'runners': bash_runners,
        },
    }
    os.makedirs(os.path.dirname(OUT_PATH), exist_ok=True)
    with open(OUT_PATH, 'w', encoding='utf-8') as f:
        json.dump(payload, f, ensure_ascii=False)
    print('inject_config: GrexLabs catalog enabled; custom models=' + str(len(custom)) +
          '; Tavily configured=' + str(bool(tavily)))


if __name__ == '__main__':
    main()
