const fs=require('fs'),path=require('path');
const root='app/src/main/java/com/astrovno/driveguard';
function str(s,i){i++;let t='',args=[];while(i<s.length){if(s[i]==='\\'){t+=s.slice(i,i+2);i+=2;continue}if(s[i]==='"')return {end:i+1,t,args};if(s[i]==='$'){let expr;if(s[i+1]==='{'){let j=i+2,k=j,depth=1;while(depth){if(s[k]==='"'){k=str(s,k).end;continue}if(s[k]==='{')depth++;if(s[k]==='}')depth--;k++}expr=s.slice(j,k-1);i=k}else{let m=s.slice(i).match(/^\$([a-zA-Z_]\w*)/);if(!m){t+=s[i++];continue}expr=m[1];i+=m[0].length}t+='{'+args.length+'}';args.push(expr);continue}t+=s[i++]}throw Error('unterminated')}
function spans(s){let result=[],i=0;while(i<s.length){if(s.startsWith('//',i)){let j=s.indexOf('\n',i);i=j<0?s.length:j;continue}if(s.startsWith('/*',i)){i=s.indexOf('*/',i)+2;continue}if(s.startsWith('"""',i)){i=s.indexOf('"""',i+3)+3;continue}if(s[i]==='"'){let x=str(s,i);result.push({...x,start:i});i=x.end}else i++}return result}
const files=fs.readdirSync(root,{recursive:true}).filter(x=>x.endsWith('.kt')).map(x=>path.join(root,x));let items=[];
for(let p of files)for(let x of spans(fs.readFileSync(p,'utf8')))if(/[А-Яа-яЁё]/.test(x.t)&&!items.includes(x.t))items.push(x.t);
fs.writeFileSync('scripts/strings-ru.json',JSON.stringify(items,null,2));items.forEach((t,i)=>console.log(i+'\t'+t));
module.exports={spans,files};
