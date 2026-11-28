from pathlib import Path
import re,json
root=Path('app/src/main/java/com/astrovno/driveguard')
def string(s,i):
    start=i;i+=1;parts=[];args=[];buf=''
    while i<len(s):
        if s[i]=='\\': buf+=s[i:i+2];i+=2;continue
        if s[i]=='"':
            parts.append(buf);return i+1,''.join(parts),args
        if s[i]=='$' and i+1<len(s):
            if s[i+1]=='{':
                j=i+2;k=j;depth=1
                while depth:
                    if s[k]=='"':k=string(s,k)[0];continue
                    if s[k]=='{':depth+=1
                    elif s[k]=='}':depth-=1
                    k+=1
                expr=s[j:k-1];i=k
            else:
                m=re.match(r'\$([a-zA-Z_]\w*)',s[i:])
                if not m:buf+=s[i];i+=1;continue
                expr=m[1];i+=len(m[0])
            args.append(expr);buf+='{'+str(len(args)-1)+'}';continue
        buf+=s[i];i+=1
    raise Exception('unterminated')
def spans(s):
    i=0
    while i<len(s):
        if s.startswith('//',i):i=s.find('\n',i) if '\n' in s[i:] else len(s);continue
        if s.startswith('/*',i):i=s.index('*/',i)+2;continue
        if s.startswith('"""',i):i=s.index('"""',i+3)+3;continue
        if s[i]=='"':
            end,template,args=string(s,i)
            yield i,end,template,args
            i=end
        else:i+=1
items={}
for p in root.rglob('*.kt'):
    for start,end,t,args in spans(p.read_text(encoding='utf-8-sig')):
        if re.search('[А-Яа-яЁё]',t): items.setdefault(t,len(items))
Path('scripts/strings-ru.json').write_text(json.dumps(items,ensure_ascii=False,indent=2),encoding='utf8')
for k,v in items.items(): print(str(v)+'\t'+k)
