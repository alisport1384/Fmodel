#!/usr/bin/env python3
"""Generate ignored config.json from Actions secrets without printing secret values."""
import base64, binascii, json, os, sys
OUT_PATH = os.path.join('app','src','main','assets','web','config.json')

def decode_secret(raw):
    raw=(raw or '').strip()
    if not raw: return None
    if raw.startswith('{') or raw.startswith('['): return raw
    try: return base64.b64decode(raw).decode('utf-8')
    except (binascii.Error, UnicodeDecodeError): return raw

def to_models(document):
    entries=document.get('models',[]) if isinstance(document,dict) else document if isinstance(document,list) else []
    result=[]
    for entry in entries:
        if not isinstance(entry,dict): continue
        origin=str(entry.get('origin') or entry.get('url') or '').rstrip('/')
        path=str(entry.get('path') or '')
        if origin and not path and '://' in origin:
            host=origin.split('://',1)[1]
            if '/' in host:
                host,tail=host.split('/',1);origin='https://'+host;path='/'+tail
        if not origin.startswith('https://') or not path: continue
        if not path.startswith('/'): path='/'+path
        key=str(entry.get('key') or '')
        if not key: continue
        result.append({'label':str(entry.get('label') or (len(result)+3)),'origin':origin,'path':path,'key':key,'protocol':str(entry.get('protocol') or 'legacy'),'modelId':str(entry.get('modelId') or entry.get('model_id') or '')})
    return result

def main():
    model_raw=os.environ.get('MODEL_CONFIG','')
    models=[]
    if model_raw.strip():
        try: models=to_models(json.loads(decode_secret(model_raw)))
        except Exception as e:
            print('inject_config: MODEL_CONFIG could not be parsed ('+type(e).__name__+')',file=sys.stderr);sys.exit(1)
    tavily=os.environ.get('TAVILY_API_KEY','').strip()
    payload={'format':'fmodel-config-1','models':models,'search':{'edgeUrl':'https://edgesearch-test-23568913.qwen-rag.workers.dev/api/v1/search','tavilyKey':tavily}}
    os.makedirs(os.path.dirname(OUT_PATH),exist_ok=True)
    with open(OUT_PATH,'w',encoding='utf-8') as f: json.dump(payload,f,ensure_ascii=False)
    print('inject_config: generated local build config; legacy model entries='+str(len(models))+'; Tavily configured='+str(bool(tavily)))
if __name__=='__main__': main()
