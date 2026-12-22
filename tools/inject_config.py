#!/usr/bin/env python3
"""Generate the ignored build config; model catalog is bundled in the app, only search keys are injected."""
import json
import os

OUT_PATH = os.path.join('app', 'src', 'main', 'assets', 'web', 'config.json')


def main():
    tavily = os.environ.get('TAVILY_API_KEY', '').strip()
    payload = {
        'format': 'fmodel-config-1',
        'models': [],
        'search': {
            'edgeUrl': 'https://edgesearch-test-23568913.qwen-rag.workers.dev/api/v1/search',
            'tavilyKey': tavily,
        },
    }
    os.makedirs(os.path.dirname(OUT_PATH), exist_ok=True)
    with open(OUT_PATH, 'w', encoding='utf-8') as f:
        json.dump(payload, f, ensure_ascii=False)
    print('inject_config: generated GrexLabs catalog config; Tavily configured=' + str(bool(tavily)))


if __name__ == '__main__':
    main()
