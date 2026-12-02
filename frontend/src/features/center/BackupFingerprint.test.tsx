import {render,screen,fireEvent} from "@testing-library/react";
import {expect,test,vi} from "vitest";
import {BackupFingerprint} from "./BackupFingerprint";
test("shows the discovered fingerprint before a separate acceptance",async()=>{
 const accept=vi.fn(),read=vi.fn().mockResolvedValue({sshHostFingerprint:"SHA256:example",sshHostKeyType:"ED25519"});
 render(<BackupFingerprint host="db" port={22} read={read} onAccept={accept}/>);
 fireEvent.click(screen.getByText("获取 SSH 指纹"));await screen.findByText("SHA256:example");expect(accept).not.toHaveBeenCalled();
 fireEvent.click(screen.getByText("核对并采用"));expect(accept).toHaveBeenCalledWith({sshHostFingerprint:"SHA256:example",sshHostKeyType:"ED25519"});
});