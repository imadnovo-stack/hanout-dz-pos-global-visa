export default async function handler(req,res){
 const [a,b]=await Promise.all([
  fetch('https://pos-dz-part1.vercel.app/pos.part1'),
  fetch('https://pos-dz-update.vercel.app/pos.part2')]);
 if(!a.ok||!b.ok){res.status(502).send('apk parts unavailable');return;}
 const buf=Buffer.concat([Buffer.from(await a.arrayBuffer()),Buffer.from(await b.arrayBuffer())]);
 res.setHeader('Content-Type','application/vnd.android.package-archive');
 res.setHeader('Content-Length',buf.length);
 res.setHeader('Cache-Control','public, max-age=300');
 res.status(200).send(buf);
}
