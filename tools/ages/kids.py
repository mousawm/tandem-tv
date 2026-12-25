import urllib.request,urllib.parse,os
h=os.path.dirname(os.path.abspath(__file__))
pre="PREFIX wdt: <http://www.wikidata.org/prop/direct/> PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#> "
def ask(q):
    r=urllib.request.urlopen(urllib.request.Request("https://qlever.cs.uni-freiburg.de/api/wikidata?query="+urllib.parse.quote(pre+q),headers={"User-Agent":"film-ratings-list/1.0","Accept":"text/tab-separated-values"}),timeout=100); return r.read().decode()
t=ask('''SELECT ?i ?l WHERE { VALUES ?p { wdt:P136 wdt:P31 wdt:P2360 } ?f ?p ?g . ?g rdfs:label ?l . FILTER(LANG(?l)="en") FILTER(REGEX(?l,"(?i)child|kid|preschool|toddler|infant")) ?f wdt:P345 ?i . FILTER(STRSTARTS(?i,"tt")) }''')
open(os.path.join(h,"kids.tsv"),"w",encoding="utf8").write(t)
import collections; print(collections.Counter(l.split("\t")[1] for l in t.splitlines()[1:]).most_common(40))
