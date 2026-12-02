import { createHash, createPrivateKey, createPublicKey, generateKeyPairSync, randomUUID, sign, verify } from "node:crypto";
import { constants, copyFile, mkdir, readFile, rename, rm, writeFile } from "node:fs/promises";
import { fileURLToPath } from "node:url";
import { crc32 } from "node:zlib";

const buildDirectory = new URL("../../.build/", import.meta.url);
const artifacts = new URL("cookie-bridge-preview/", buildDirectory);
const signingDirectory = new URL("cookie-bridge-signing/", buildDirectory);
const signingKey = new URL("edge-preview.pem", signingDirectory);
const files = [
  ["edge", "worker.js"],
  ["firefox", "background.js"],
  ["firefox", "bridge-page.js"],
  ["firefox", "popup.css"],
  ["firefox", "popup.html"],
  ["firefox", "popup.js"],
  ["firefox", "protocol.js"]
];

function makeZip(entries) {
  const localFiles = [];
  const centralDirectory = [];
  let localLength = 0;
  let centralLength = 0;
  for (const [name, contents] of entries) {
    const filename = Buffer.from(name, "utf8");
    // Use stored entries and a fixed timestamp for this small, reproducible archive.
    const local = Buffer.alloc(30);
    local.writeUInt32LE(0x04034b50, 0);
    local.writeUInt16LE(20, 4);
    local.writeUInt16LE(0x0800, 6);
    local.writeUInt16LE(0x0021, 12);
    local.writeUInt32LE(crc32(contents), 14);
    local.writeUInt32LE(contents.length, 18);
    local.writeUInt32LE(contents.length, 22);
    local.writeUInt16LE(filename.length, 26);

    const central = Buffer.alloc(46);
    central.writeUInt32LE(0x02014b50, 0);
    central.writeUInt16LE(20, 4);
    local.copy(central, 6, 4);
    central.writeUInt32LE(localLength, 42);

    localFiles.push(local, filename, contents);
    centralDirectory.push(central, filename);
    localLength += local.length + filename.length + contents.length;
    centralLength += central.length + filename.length;
  }

  const end = Buffer.alloc(22);
  end.writeUInt32LE(0x06054b50, 0);
  end.writeUInt16LE(entries.length, 8);
  end.writeUInt16LE(entries.length, 10);
  end.writeUInt32LE(centralLength, 12);
  end.writeUInt32LE(localLength, 16);
  return Buffer.concat([...localFiles, ...centralDirectory, end]);
}

async function loadSigningKey() {
  try {
    return createPrivateKey(await readFile(signingKey));
  } catch (error) {
    if (error.code !== "ENOENT") throw error;
  }
  const { privateKey } = generateKeyPairSync("rsa", { modulusLength: 2048 });
  const temporaryKey = new URL(randomUUID() + ".pem", signingDirectory);
  try {
    await writeFile(temporaryKey, privateKey.export({ type: "pkcs8", format: "pem" }), {
      flag: "wx", mode: 0o600
    });
    await copyFile(temporaryKey, signingKey, constants.COPYFILE_EXCL);
  } catch (error) {
    if (error.code !== "EEXIST") throw error;
  } finally {
    await rm(temporaryKey, { force: true });
  }
  return createPrivateKey(await readFile(signingKey));
}

function littleEndian32(value) {
  const bytes = Buffer.alloc(4);
  bytes.writeUInt32LE(value);
  return bytes;
}

function varint(value) {
  const bytes = [];
  while (value > 0x7f) {
    bytes.push((value & 0x7f) | 0x80);
    value >>>= 7;
  }
  bytes.push(value);
  return Buffer.from(bytes);
}

function bytesField(field, value) {
  return Buffer.concat([varint(field * 8 + 2), varint(value.length), value]);
}

function makeCrx(archive, privateKey) {
  if (privateKey.asymmetricKeyType !== "rsa") throw new Error("CRX3 requires an RSA signing key");
  const publicKey = createPublicKey(privateKey);
  const publicDer = publicKey.export({ type: "spki", format: "der" });
  const extensionId = createHash("sha256").update(publicDer).digest().subarray(0, 16);
  const signedHeader = bytesField(1, extensionId);
  // Match the RSA developer proof in Chromium's CRX3 creator.
  const signedBytes = Buffer.concat([
    Buffer.from("CRX3 SignedData\0"), littleEndian32(signedHeader.length), signedHeader, archive
  ]);
  const signature = sign("sha256", signedBytes, privateKey);
  if (!verify("sha256", signedBytes, publicKey, signature)) throw new Error("CRX3 signature verification failed");
  const proof = Buffer.concat([bytesField(1, publicDer), bytesField(2, signature)]);
  const header = Buffer.concat([bytesField(2, proof), bytesField(10000, signedHeader)]);
  return Buffer.concat([Buffer.from("Cr24"), littleEndian32(3), littleEndian32(header.length), header, archive]);
}

async function writeArtifact(filename, data) {
  const target = new URL(filename, artifacts);
  const temporary = new URL(randomUUID() + ".tmp", artifacts);
  try {
    await writeFile(temporary, data, { flag: "wx" });
    await rename(temporary, target);
  } finally {
    await rm(temporary, { force: true });
  }
  console.log(fileURLToPath(target));
}

await Promise.all([mkdir(artifacts, { recursive: true }), mkdir(signingDirectory, { recursive: true })]);
const manifest = await readFile(new URL("./edge/manifest.json", import.meta.url));
const { version } = JSON.parse(manifest.toString("utf8"));
const artifactName = `video-downloader-cookie-chromium-${version}`;
const entries = await Promise.all(files.map(async ([directory, name]) => [
  name, await readFile(new URL("./" + directory + "/" + name, import.meta.url))
]));
const archive = makeZip([["manifest.json", manifest], ...entries]);
const packageData = makeCrx(archive, await loadSigningKey());
await writeArtifact(artifactName + ".zip", archive);
await writeArtifact(artifactName + ".crx", packageData);
