import urllib.request,urllib.parse,time,os,sys
here=os.path.dirname(os.path.abspath(__file__))
props="P1657 P2629 P1981 P2684 P2637 P2758 P3834 P3216 P2756 P5201 P3650 P3156 P3306 P5150 P2363".split()
def ask(name,q):
    out=os.path.join(here,name+".tsv")
    if os.path.exists(out): return
    for _ in range(6):
        time.sleep(66)
        try:
            r=urllib.request.urlopen(urllib.request.Request("https://query.wikidata.org/sparql?query="+urllib.parse.quote(q),headers={"User-Agent":"film-ratings-list/1.0","Accept":"text/tab-separated-values"}),timeout=90)
            b=r.read(); open(out,"wb").write(b); print(name,len(b),b.count(b"\n"),flush=True); return
        except urllib.error.HTTPError as e:
            w=int(e.headers.get("Retry-After") or 0) if (e.headers.get("Retry-After") or "").isdigit() else 0
            print(name,e.code,w,flush=True); time.sleep(min(w,300))
        except Exception as e: print(name,e,flush=True)
ask("labels","SELECT DISTINCT ?p ?r ?l WHERE { VALUES ?p {%s} { SELECT DISTINCT ?p ?r WHERE { VALUES ?p {%s} ?f ?p ?r } } ?r rdfs:label ?l FILTER(lang(?l)='en') }"%((" ".join("wdt:"+p for p in props),)*2))
for p in props: ask(p,"SELECT ?i ?r WHERE { ?f wdt:%s ?r; wdt:P345 ?i }"%p)
print("done",flush=True)
