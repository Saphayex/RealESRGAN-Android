"""Produce source bundle only: intentionally excludes private state, builds and signing."""
from pathlib import Path
from zipfile import ZipFile,ZIP_DEFLATED
root=Path(__file__).resolve().parent
out=root/'dist'/'RealESRGAN-1.0.1-可编辑源码.zip'
out.parent.mkdir(parents=True, exist_ok=True)
allow=['README.md','BUILD.md','PLAN.md','INTERFACES.md','CONTRACT.md','安装与验收.md','build.sh','package-source.py',
       'app','build-tools','tests','licenses']
files=[]
for top in allow:
    p=root/top
    if p.is_file():
        files.append(p)
    elif p.is_dir():
        files += sorted(x for x in p.rglob('*') if x.is_file() and not x.is_symlink()
                        and not set(x.parts)&{'__pycache__','.git','experimental-native','experimental-ui'} and not x.suffix in ('.apk','.dex','.so','.pyc','.log'))
assert (root/'app/src/main/assets/models/realesrgan-x4plus.bin') in files
tmp=out.with_suffix('.tmp')
with ZipFile(tmp,'w',compression=ZIP_DEFLATED,compresslevel=5) as z:
    for f in files:
        z.write(f,'RealESRGAN-Android/'+f.relative_to(root).as_posix())
with ZipFile(tmp) as z:
    assert len(z.namelist())==len(files) and z.testzip() is None
    assert not any('/private-signing/' in n or n.endswith('.p12') for n in z.namelist())
tmp.replace(out)
print(out.name,out.stat().st_size,len(files))
