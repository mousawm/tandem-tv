import os,re,struct,sys,json,urllib.request,collections
h=os.path.dirname(os.path.abspath(__file__))
M={"P1657":{"G":0,"PG":8,"GP":8,"M/PG":8,"M":12,"PG-13":13,"R":17,"NC-17":18,"X":18},
"P2629":{"U certificate":0,"Uc certificate":0,"PG certificate":8,"A certificate":8,"12 certificate":12,"12A certificate":12,"AA certificate":14,"15A certificate":15,"15 certificate":15,"18 certificate":18,"X certificate":18,"H certificate":16,"Rejected":18,"R18 certificate":18},
"P1981":{"FSK 0":0,"FSK 6":6,"FSK 12":12,"FSK 16":16,"FSK 18":18},
"P2684":{"AL":0,"9":9,"12":12,"14":14,"16":16,"18":18},
"P2637":{"0+":0,"6+":6,"7+":7,"12+":12,"16+":16,"18+":18},
"P3834":{"AA":0,"A":0,"B":12,"B15":15,"C":18,"D":18},
"P3216":{"L":0,"10":10,"12":12,"14":14,"16":16,"18":18},
"P5201":{"G":0,"PG":8,"PG13":13,"NC16":16,"M18":18,"R21":18,"ADV16":16,"R(A)":18},
"P3650":{"free for all ages":0,"free from 6 years":6,"free from 8 years":8,"free from 10 years":10,"free from 12 years":12,"free from 14 years":14,"free from 16 years":16},
"P3156":{"G":0,"G8+":8,"PG":10,"M":14,"M15+":15,"MA 15+":15,"R 18+":18,"X 18+":18,"RC":18},
"P3306":{"general audiences":0,"Particularly suitable for kids":0,"Not recommended for children under 7":7,"not recommended for children under 12":12,"Not recommended for minors under 16":16,"not recommended for minors under 18":18,"X-rated":18},
"P5150":{"M/3":3,"M/6":6,"M/12":12,"M/14":14,"M/16":16,"M/18":18},
"P2363":{"Category I":0,"Category II":6,"Category III":12,"Category IV":16,"Category V":18,"Category VI":18},
# France and Japan let most things through, so those two only ever count as a warning.
"P2758":{"no minors under twelve":12,"no minors under sixteen":16,"no minors under eighteen":18,"X rating (pornographic content)":18,"X rating (incitement to violence)":18,"Prohibited":18},
"P2756":{"PG12":12,"R15+":15,"R18+":18}}
got=collections.defaultdict(dict)
for p,m in M.items():
    for l in open(os.path.join(h,p+".tsv"),encoding="utf8").read().splitlines()[1:]:
        i,r=l.split("\t")[:2]; i=i.strip('"'); r=re.sub(r'"@en$','',r).strip('"')
        if re.fullmatch(r"tt\d{5,9}",i) and r in m: got[i][p]=max(got[i].get(p,0),m[r])
out={}
K={"children's film","children's television series","children's television","children's television program","children's anime","preschool education","preschool","children's comedy television series","film and series for children","children's television sitcom","children and youth program"}
kids={l.split("\t")[0].strip('"') for l in open(os.path.join(h,"kids.tsv"),encoding="utf8").read().splitlines()[1:] if re.sub(r'"@en$','',l.split("\t")[1]).strip('"') in K}
for i in kids:
    if re.fullmatch(r"tt\d{5,9}",i) and i not in got: got[i]["kids"]=7
for i,d in got.items():
    v=sorted(d.values()); a=v[len(v)//2]
    # Most of Europe rates a film as harmless, not as made for children, so a low rating there isn't enough by itself.
    e=sorted(x for p,x in d.items() if p in ("P1657","P2629","P3156","P5201"))
    if e: a=max(a,e[len(e)//2])
    elif i not in kids: a=max(a,13)
    if max(v)==18 and a<12 and not e: a=12   # one country banning it for minors is worth heeding
    n=int(i[2:])
    if n< 1<<26: out[n]=a
b=[n<<5|a for n,a in sorted(out.items())]
open(sys.argv[1],"wb").write(struct.pack(">I",len(b))+b"".join(struct.pack(">I",x) for x in b))
print(len(b),"titles",collections.Counter(a for a in out.values()))
names={"tt0133093":"Matrix","tt0114709":"Toy Story","tt2294629":"Frozen","tt0108778":"Friends","tt0903747":"Breaking Bad","tt0944947":"GoT","tt0068646":"Godfather","tt0110357":"Lion King","tt0241527":"Harry Potter 1","tt0417299":"Avatar TLA","tt0096697":"Simpsons","tt0107290":"Jurassic Park","tt0063350":"Night of LD","tt4574334":"Stranger Things"}
print({v:out.get(int(k[2:])) for k,v in names.items()})
