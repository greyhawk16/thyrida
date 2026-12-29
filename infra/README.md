# Run your own server

English | [한국어](README-KO.md)

This creates one server in the AWS Seoul region. Run all commands in a terminal on your own computer: the built-in terminal on Mac and Linux, PowerShell on Windows 10 and 11. Where the commands differ, both are shown. Where there is only one, it is the same everywhere.

## Before you start

- **Cost:** you pay for the server (t3.micro), a fixed IP address and 16 GB of disk for as long as they are on. That is about US$15 a month. Turn on a cost alert under Budgets in the AWS console.
- **Free plan:** on the free plan of a new AWS account, the account is closed and the server stops after 6 months or when the credits run out. If you do not upgrade to the paid plan within 90 days after that, everything is deleted, including the chats. If you plan to keep the server, [upgrade to the paid plan](https://docs.aws.amazon.com/awsaccountbilling/latest/aboutv2/free-tier-plans.html) before then.
- **Do not share the account with other uses.** An account used only for the messenger is safest.
- **There are no backups.** Do not take disk snapshots either. With a snapshot, someone could bring back a destroyed key share or reset the count of wrong passwords. If you lose the disk, you lose the chats.

Install these:

- [AWS CLI](https://docs.aws.amazon.com/cli/latest/userguide/getting-started-install.html) 2.32 or later. The old installer named `awscli-bundle` is version 1 and does not work
- [Session Manager plugin](https://docs.aws.amazon.com/systems-manager/latest/userguide/session-manager-working-with-install-plugin.html) 1.2.764.0 or later. Older versions cannot connect to the server from May 28, 2027
- [Terraform](https://developer.hashicorp.com/terraform/install) 1.10 or later

On a Mac with Homebrew, you can install them all at once. Then open a new terminal window and check the versions.

```
brew install awscli
brew install --cask session-manager-plugin
brew install hashicorp/tap/terraform
aws --version && session-manager-plugin --version && terraform version
```

On Windows, open PowerShell from the Start menu (Terminal on Windows 11) and install them with `winget`. If it asks you to agree to the terms the first time, type `Y`. If a window asks for permission to install, allow it.

```
winget install -e --id Git.Git
winget install -e --id Amazon.AWSCLI
winget install -e --id Amazon.SessionManagerPlugin
winget install -e --id Hashicorp.Terraform
```

Then **open a new PowerShell window** and check the versions. The old window cannot find the commands you just installed.

```
git --version
aws --version
session-manager-plugin --version
terraform version
```

## 1. Create a deployment user

Use the root user only for this step. Root must have MFA turned on. Do not create access keys for root.

1. In the AWS console, go to **IAM → Policies → Create policy → JSON**, paste the contents of [`deploy-policy.json`](deploy-policy.json), and name the policy `mailbox-deploy`.
2. In **IAM → Users → Create user**, create `mailbox-deploy` and allow console access. Under “Attach policies directly”, give it only two policies: `mailbox-deploy` and `SignInLocalDevelopmentAccess`.
3. Sign in as this user and register MFA under the account name at the top right → **Security credentials**. Do not create access keys. When you deploy, `aws login` gives you short-lived permissions.

Do not grant administrator access (`AdministratorAccess`) or `PowerUserAccess`. The first can change the whole account. The second is broad, yet it cannot create the server's role, so the deployment fails. These are the permissions in `deploy-policy.json`:

| Permission | Used for |
| --- | --- |
| Creating and connecting EC2 resources | The server, disks, fixed IP, its own network and firewall. Not restricted by tag |
| Stopping and deleting EC2 resources | Only those tagged `Project=mailbox` |
| IAM roles | Only roles whose names start with `mailbox-`. The only policy that can be attached is the one for Session Manager access |
| Session Manager | Connecting to servers with the tag. SSH keys and port 22 are not used |

This user can delete or connect to only what is tagged `Project=mailbox`, and cannot create EC2 servers outside the Seoul region. But it can change the firewalls and settings of other servers in the same region even if they do not have the tag. That is why we recommend a separate account for the messenger. To use another region, replace every `ap-northeast-2` in `deploy-policy.json` and in the commands below, and add `-var region=<region>` to `terraform apply`.

## 2. Create the server

Mac, Linux:

```
git clone https://github.com/greyhawk16/thyrida
cd thyrida/infra
aws login --profile mailbox --region ap-northeast-2
eval "$(aws configure export-credentials --profile mailbox --format env)"
aws sts get-caller-identity --query Arn
terraform init
terraform apply
```

Windows (PowerShell):

```
git clone https://github.com/greyhawk16/thyrida
cd thyrida\infra
aws login --profile mailbox --region ap-northeast-2
aws configure export-credentials --profile mailbox --format powershell | Out-String | Invoke-Expression
aws sts get-caller-identity --query Arn
terraform init
terraform apply
```

When `aws login` opens a browser, sign in as `mailbox-deploy`. The line with `export-credentials` lends the permissions you signed in with to this terminal for a short time. Check that the output of `aws sts get-caller-identity` ends in `:user/mailbox-deploy`. If it ends in `:root`, stop and sign in again. If you are told along the way that your credentials have expired, run the line with `export-credentials` again. If that does not help, start again from `aws login`.

When the list of things to create appears, check that it says `Plan: 14 to add, 0 to change, 0 to destroy` and type `yes`. At the end you get the server's address (`address`) and the command to connect (`connect`). It takes a few more minutes for the server to be ready.

**Do not delete the `terraform.tfstate` file.** It is the list of what was created. Without it, you cannot change or remove anything with Terraform. It contains no secrets.

## 3. Invite people

Connect with the command shown under `connect`, then run the commands below. From here on you are inside the server, so the commands are the same on Windows.

```
msgctl status
msgctl invite
```

You get a QR code and a nine-word phrase. On the phone, open the app and scan the QR code or type in the phrase. They are the same invite, so only one of them can be used, once, within 24 hours. Create a new invite for each person. If the QR code looks broken, use the phrase.

- Show the QR code in person, or read the phrase out over the phone. Whoever uses it first joins.
- App 0.25 and later can join only a server that is 0.1.7 or later. If joining is refused, check the server version with `msgctl status` first.
- For the app password, it is best to use the four words the app suggests. A short password you made up yourself will not hold if both the server and the phone are taken.
- Nobody can recover a forgotten password.

## Administration

Use these after you connect.

| Command | What it does |
| --- | --- |
| `msgctl status` | Shows the version, number of members, disk use and recent errors |
| `msgctl members` | Lists member numbers |
| `msgctl remove <number>` | Removes a member and erases their key share and chats. This cannot be undone |
| `msgctl update` | Finds the latest signed version and switches to it after asking. If it does not start, goes back to the previous one. If the new version changes `msgctl` itself, it shows the changes and asks first |
| `msgctl update <version>@sha256:<digest>` | Switches to exactly that image without checking a signature |

### Updating

The `Latest:` line of `msgctl status` tells you whether there is a new version. `msgctl update` downloads the [`RELEASE`](RELEASE) file of the repository, checks its signature, shows the version, date and note, and waits for `yes`. If the signature is wrong or the version is not higher than the one running, nothing is changed. Nothing updates by itself.

- Releases are signed with a key that exists only on the project owner's computer. The public key is inside `msgctl`, and its fingerprint is in [SECURITY.md](../SECURITY.md). Someone who takes over the GitHub account can change `RELEASE` or the image, but the signature will not match and the server will not take it.
- If, after an update, the changes to `msgctl` come with a **warning that the key is different**, do not accept them. First check whether the project has announced a new key.
- A version that warns that it changes how data is stored cannot go back to the previous version once it has started. If it does not start, the server stays stopped instead of going back. The server program does not open data in a newer format than its own.
- If a new version tells you to update to another version first, go through that version.
- The server writes the highest signed version it has seen to `/etc/mailbox.seen`. If it later receives a lower one, someone may be hiding a newer version, and it refuses it. If you know why the version went down, delete that file and try again. It cannot tell if a version was hidden from the start, so look at the date on the `Latest:` line.

`msgctl update <version>@sha256:<digest>` does not check a signature. Use it only to go back to an older version, to update a server on 0.1.11 or older for the first time, or to run your own image. Give the digest too, like the line in [`INSTALL`](INSTALL) (`0.1.11@sha256:…`). A version without a digest is refused, because a tag can later be pointed at a different image.

The `msgctl` of a server on 0.1.11 or older knows nothing about signatures. Update it once the old way (`msgctl update <the line in INSTALL>`) and accept the new `msgctl` it shows. That one time you are trusting the GitHub repository. After that, `msgctl update` is enough.

If you copied the repository and run your own image, write `REPO=owner/name` and `RELEASE_KEY="ssh-ed25519 …"` (your public key, one line) in `/etc/mailbox.conf`.

When you update from 0.1.10 or older, first run the command below once on the server. At its first start the new version fills 3 GB of space for photos, which takes a while, and the old `msgctl` goes back to the previous version after about 30 seconds.

```
sudo sed -i 's/seq 30/seq 240/' /usr/local/bin/msgctl
```

After the server restarts, people who use “New message alerts” have to open the app once before they get alerts again.

Install system security updates every two or three months. The server is unreachable for 1 to 2 minutes.

```
sudo dnf upgrade --releasever=latest -y && sudo reboot
```

When you are done, run `aws logout --profile mailbox` on your computer.

## Records AWS keeps

Message contents and the IP addresses of connected phones are not recorded. AWS keeps the records below by default, and they cannot be turned off. Sign in as root or an administrator to see them. `mailbox-deploy` has no permission to view them.

| Where in the console | What is kept | For how long |
| --- | --- | --- |
| CloudTrail → Event history | Who operated AWS, when, and from which IP. This includes creating the server and Session Manager connections | 90 days |
| CloudWatch → Metrics → EC2 | The server's CPU use and the amount of data sent and received | 63 days at 5-minute detail, 15 months at 1-hour detail |

**The graph of data volume can reveal what time of day people talk.** The fewer people use the server, the clearer it is. It does not show who talked to whom or about what.

These should stay off:

- **VPC flow logs:** they record the IP addresses that connect
- **CloudWatch and S3 logging for Session Manager:** when on, even the invites shown by `msgctl invite` are recorded
- **CloudTrail trails:** they keep operation records for longer than 90 days

## Remove the server

This erases every member's chats and cannot be undone. Work in the folder you created the server from, the one that holds `terraform.tfstate`. The fixed IP and the disk are locked against accidental deletion, so unlock them first.

Mac, Linux:

```
cd thyrida/infra
sed -i.bak 's/prevent_destroy = true/prevent_destroy = false/' main.tf
grep prevent_destroy main.tf
unset AWS_ACCESS_KEY_ID AWS_SECRET_ACCESS_KEY AWS_SESSION_TOKEN
aws login --profile mailbox --region ap-northeast-2
eval "$(aws configure export-credentials --profile mailbox --format env)"
aws sts get-caller-identity --query Arn
terraform destroy
```

Windows (PowerShell):

```
cd thyrida\infra
Copy-Item main.tf main.tf.bak
$file = "$PWD\main.tf"
[IO.File]::WriteAllText($file, [IO.File]::ReadAllText($file).Replace('prevent_destroy = true', 'prevent_destroy = false'))
Select-String prevent_destroy main.tf
Remove-Item Env:AWS_ACCESS_KEY_ID, Env:AWS_SECRET_ACCESS_KEY, Env:AWS_SESSION_TOKEN -ErrorAction SilentlyContinue
aws login --profile mailbox --region ap-northeast-2
aws configure export-credentials --profile mailbox --format powershell | Out-String | Invoke-Expression
aws sts get-caller-identity --query Arn
terraform destroy
```

- The `sed` line (on Windows, the lines from `Copy-Item` to `WriteAllText`) removes the two locks in `main.tf` and keeps the original as `main.tf.bak`. The next line should print `prevent_destroy = false` twice.
- The lines from `unset` (on Windows, `Remove-Item`) to the one with `export-credentials` drop old credentials and sign in again. When `aws login` opens the browser, sign in as `mailbox-deploy`. Check that the line after that prints a result ending in `:user/mailbox-deploy`.
- `terraform destroy` lists what it will delete. Check that it says `0 to add, 0 to change`, then type `yes`. It is finished only when it prints `Destroy complete!`. If you see `ExpiredToken`, start again from the `unset` line (on Windows, `Remove-Item`).

Once everything is deleted, restore `main.tf`. It should print `prevent_destroy = true` twice. If you skip this, the next server you create is not protected against accidental deletion.

Mac, Linux:

```
mv main.tf.bak main.tf
grep prevent_destroy main.tf
```

Windows (PowerShell):

```
Move-Item -Force main.tf.bak main.tf
Select-String prevent_destroy main.tf
```

Finally, check two things.

1. In EC2 in the AWS console, check that no instance, volume or Elastic IP is left. Anything left keeps costing money.
2. If you will not use it again, also delete the `mailbox-deploy` user and policy in IAM.
