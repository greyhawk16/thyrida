# 서버 한 대를 만든다. 쓰는 법은 README-KO.md에 있다.
terraform {
  required_version = ">= 1.10"
  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "~> 6.0"
    }
  }
}

variable "region" {
  type    = string
  default = "ap-northeast-2"
}

# 처음 설치할 때만 쓴다. 그 뒤에는 서버에서 msgctl update로 바꾼다.
# 이름표는 나중에 다른 이미지를 가리키게 바꿀 수 있으므로, 올린 이미지의 해시까지 INSTALL에 적어 둔다.
locals {
  server_version = trimspace(file("${path.module}/INSTALL"))
}

variable "image" {
  type    = string
  default = "ghcr.io/greyhawk16/mailbox-messenger"
}

# deploy-policy.json은 이 태그와 mailbox-로 시작하는 이름에만 권한을 준다.
provider "aws" {
  region = var.region
  default_tags {
    tags = { Project = "mailbox" }
  }
}

data "aws_ssm_parameter" "system" {
  name = "/aws/service/ami-amazon-linux-latest/al2023-ami-kernel-default-x86_64"
}

data "aws_availability_zones" "usable" {
  state = "available"
}

resource "aws_vpc" "main" {
  cidr_block = "10.70.0.0/24"
}

resource "aws_internet_gateway" "main" {
  vpc_id = aws_vpc.main.id
}

resource "aws_subnet" "main" {
  vpc_id            = aws_vpc.main.id
  cidr_block        = "10.70.0.0/26"
  availability_zone = data.aws_availability_zones.usable.names[0]
  lifecycle {
    ignore_changes = [availability_zone]
  }
}

resource "aws_route_table" "main" {
  vpc_id = aws_vpc.main.id
  route {
    cidr_block = "0.0.0.0/0"
    gateway_id = aws_internet_gateway.main.id
  }
}

resource "aws_route_table_association" "main" {
  subnet_id      = aws_subnet.main.id
  route_table_id = aws_route_table.main.id
}

# 443번만 연다. 관리는 Session Manager로 하므로 SSH는 열지 않는다.
resource "aws_security_group" "main" {
  name_prefix = "mailbox-"
  vpc_id      = aws_vpc.main.id
  ingress {
    from_port   = 443
    to_port     = 443
    protocol    = "tcp"
    cidr_blocks = ["0.0.0.0/0"]
  }
  egress {
    from_port   = 0
    to_port     = 0
    protocol    = "-1"
    cidr_blocks = ["0.0.0.0/0"]
  }
}

resource "aws_iam_role" "server" {
  name = "mailbox-server"
  assume_role_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect    = "Allow"
      Action    = "sts:AssumeRole"
      Principal = { Service = "ec2.amazonaws.com" }
    }]
  })
}

resource "aws_iam_role_policy_attachment" "session_manager" {
  role       = aws_iam_role.server.name
  policy_arn = "arn:aws:iam::aws:policy/AmazonSSMManagedInstanceCore"
}

resource "aws_iam_instance_profile" "server" {
  name = "mailbox-server"
  role = aws_iam_role.server.name
}

# 주소가 바뀌면 모든 앱이 서버를 잃는다.
resource "aws_eip" "main" {
  domain = "vpc"
  lifecycle {
    prevent_destroy = true
  }
}

# 대화가 있는 디스크. 스냅샷은 만들지 않는다. 있으면 파기한 열쇠 조각과 틀린 횟수를 되돌릴 수 있다.
resource "aws_ebs_volume" "data" {
  availability_zone = aws_subnet.main.availability_zone
  size              = 8
  type              = "gp3"
  encrypted         = true
  lifecycle {
    prevent_destroy = true
  }
}

resource "aws_instance" "server" {
  ami                    = data.aws_ssm_parameter.system.insecure_value
  instance_type          = "t3.micro"
  subnet_id              = aws_subnet.main.id
  vpc_security_group_ids = [aws_security_group.main.id]
  iam_instance_profile   = aws_iam_instance_profile.server.name
  user_data = templatefile("${path.module}/setup.sh.tftpl", {
    volume_id = aws_ebs_volume.data.id
    image     = var.image
    version   = local.server_version
    address   = aws_eip.main.public_ip
    msgctl    = base64encode(file("${path.module}/msgctl"))
  })
  root_block_device {
    volume_type = "gp3"
    volume_size = 8
    encrypted   = true
  }
  metadata_options {
    http_tokens                 = "required"
    http_put_response_hop_limit = 1
  }
  tags = { Name = "mailbox-server" }
  # 새 시스템 이미지가 나올 때마다 서버를 다시 만들지 않는다.
  lifecycle {
    ignore_changes = [ami, user_data]
  }
  depends_on = [aws_route_table_association.main, aws_iam_role_policy_attachment.session_manager]
}

resource "aws_volume_attachment" "data" {
  device_name = "/dev/sdf"
  volume_id   = aws_ebs_volume.data.id
  instance_id = aws_instance.server.id
  # 서버를 다시 만들 때 쓰는 중인 디스크를 억지로 떼지 않는다.
  stop_instance_before_detaching = true
}

resource "aws_eip_association" "main" {
  allocation_id = aws_eip.main.id
  instance_id   = aws_instance.server.id
}

output "address" {
  value = aws_eip.main.public_ip
}

output "connect" {
  description = "Command to connect to the server. Then use msgctl."
  value       = "aws ssm start-session --region ${var.region} --target ${aws_instance.server.id}"
}
