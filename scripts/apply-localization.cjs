const fs=require('fs');const {spans,files}=require('./localize.cjs');
const ru=JSON.parse(fs.readFileSync('scripts/strings-ru.json','utf8'));const en=fs.readFileSync('scripts/strings-en.txt','utf8').trim().split(/\r?\n/);
if(ru.length!==en.length)throw Error(`catalog ${ru.length} != ${en.length}`);
const excluded=new Set([ru[1],ru[58]]); // TTS uses the independently selected voice language.
function convert(s){let all=spans(s);for(let x of all.reverse())if(/[А-Яа-яЁё]/.test(x.t)&&!excluded.has(x.t))s=s.slice(0,x.start)+'L10n.text("'+x.t+'"'+x.args.map(a=>', '+convert(a)).join('')+')'+s.slice(x.end);return s;}
for(let file of files){let s=fs.readFileSync(file,'utf8');let next=convert(s);if(next!==s){next=next.replace(/(package [^\r\n]+)/,'$1\nimport com.astrovno.driveguard.core.L10n');fs.writeFileSync(file,next)}}
let entries=ru.map((r,i)=>'        "'+r+'" to "'+en[i].replace(/(?<!\\)"/g,'\\"')+'"').join(',\n');
fs.writeFileSync('app/src/main/java/com/astrovno/driveguard/core/L10n.kt',`package com.astrovno.driveguard.core

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf

/** A presentation catalog shared by Compose, accessibility and native overlay views.
 * Language changes invalidate Compose readers without restarting the trip or Activity.
 * The language code is persisted in DataStore, never in this catalog.
 */
object L10n {
    var language by mutableStateOf("ru")
    fun text(template: String, vararg arguments: Any?): String {
        val translated = if(language == "en") english[template] ?: template else template
        return Regex("\\\\{(\\\\d+)\\\\}").replace(translated) { match -> arguments.getOrNull(match.groupValues[1].toInt())?.toString() ?: match.value }
    }
    val locale: java.util.Locale get() = java.util.Locale.forLanguageTag(language)
    private val english = mapOf(
${entries}
    )
}
`);
