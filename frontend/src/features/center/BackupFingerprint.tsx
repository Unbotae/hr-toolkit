import {useState} from "react";
export type Fingerprint={sshHostFingerprint:string;sshHostKeyType:string};
export function BackupFingerprint({host,port,read,onAccept}:{host:string;port:number;read:()=>Promise<Fingerprint>;onAccept:(value:Fingerprint)=>void}){
 const [candidate,setCandidate]=useState<Fingerprint|null>(null),[busy,setBusy]=useState(false),[error,setError]=useState("");
 async function fetchKey(){setCandidate(null);setError("");setBusy(true);try{setCandidate(await read());}catch(e){setError(e instanceof Error?e.message:"SSH 指纹读取失败");}finally{setBusy(false);}}
 return <div className="backup-host-fingerprint"><button type="button" disabled={busy||!host.trim()||port<1||port>65535} onClick={()=>void fetchKey()}>{busy?"正在获取":"获取 SSH 指纹"}</button>
 {candidate&&<div role="status"><p>{host}:{port} · {candidate.sshHostKeyType}</p><code>{candidate.sshHostFingerprint}</code><button type="button" onClick={()=>{onAccept(candidate);setCandidate(null);}}>核对并采用</button></div>}
 {error&&<p role="alert">{error}</p>}</div>;
}