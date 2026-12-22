# One DevFlow environment: network access rules, a DNS name and (optionally) its PostgreSQL database
variable "team" {
  type = string
}

variable "project" {
  type = string
}

variable "environment" {
  type = string
}

variable "runtime" {
  type = string
}

variable "database" {
  type = string
}

variable "cpu_millicores" {
  type = number
}

variable "memory_mib" {
  type = number
}

variable "vpc_id" {
  type = string
}

variable "vpc_cidr" {
  type = string
}

variable "private_subnet_ids" {
  type = list(string)
}

variable "dns_zone_id" {
  type = string
}

variable "dns_zone" {
  type = string
}

variable "enable_rds" {
  description = "Create RDS when the project uses PostgreSQL; off on LocalStack community, which has no RDS"
  type        = bool
  default     = true
}

variable "enable_ecr" {
  description = "Create the environment's image repository; off on LocalStack community, which has no ECR"
  type        = bool
  default     = true
}

locals {
  name       = "${var.team}-${var.project}-${var.environment}"
  production = var.environment == "production"
  create_db  = var.enable_rds && var.database == "postgresql"
  tags = {
    "devflow:team"        = var.team
    "devflow:project"     = var.project
    "devflow:environment" = var.environment
    "devflow:runtime"     = var.runtime
  }
}

resource "aws_security_group" "app" {
  name        = "${local.name}-app"
  description = "DevFlow ${local.name} workload"
  vpc_id      = var.vpc_id
  tags        = local.tags
}

resource "aws_vpc_security_group_ingress_rule" "app_http" {
  security_group_id = aws_security_group.app.id
  description       = "HTTP from inside the platform VPC"
  cidr_ipv4         = var.vpc_cidr
  ip_protocol       = "tcp"
  from_port         = 8080
  to_port           = 8080
}

resource "aws_vpc_security_group_egress_rule" "app_all" {
  security_group_id = aws_security_group.app.id
  cidr_ipv4         = "0.0.0.0/0"
  ip_protocol       = "-1"
}

resource "aws_route53_record" "app" {
  zone_id = var.dns_zone_id
  name    = "${var.project}-${var.environment}.${var.team}.${var.dns_zone}"
  type    = "CNAME"
  ttl     = 60
  records = ["ingress.${var.dns_zone}"]
}

resource "aws_security_group" "db" {
  count       = var.database == "postgresql" ? 1 : 0
  name        = "${local.name}-db"
  description = "DevFlow ${local.name} database"
  vpc_id      = var.vpc_id
  tags        = local.tags
}

resource "aws_vpc_security_group_ingress_rule" "db_from_app" {
  count                        = var.database == "postgresql" ? 1 : 0
  security_group_id            = aws_security_group.db[0].id
  description                  = "PostgreSQL from the app only"
  referenced_security_group_id = aws_security_group.app.id
  ip_protocol                  = "tcp"
  from_port                    = 5432
  to_port                      = 5432
}

resource "aws_db_subnet_group" "this" {
  count      = local.create_db ? 1 : 0
  name       = local.name
  subnet_ids = var.private_subnet_ids
  tags       = local.tags
}

# The master password is generated and rotated by RDS in Secrets Manager, so it never appears in Terraform state
resource "aws_db_instance" "this" {
  count                       = local.create_db ? 1 : 0
  identifier                  = local.name
  engine                      = "postgres"
  engine_version              = "17"
  instance_class              = local.production ? "db.t4g.medium" : "db.t4g.micro"
  allocated_storage           = 20
  storage_encrypted           = true
  db_name                     = replace(var.project, "-", "_")
  username                    = "app"
  manage_master_user_password = true
  db_subnet_group_name        = aws_db_subnet_group.this[0].name
  vpc_security_group_ids      = [aws_security_group.db[0].id]
  multi_az                    = local.production
  backup_retention_period     = local.production ? 14 : 1
  deletion_protection         = local.production
  skip_final_snapshot         = !local.production
  final_snapshot_identifier   = local.production ? "${local.name}-final" : null
  publicly_accessible         = false
  tags                        = local.tags
}

# One repository per environment, so production images can only be pushed through a promotion step
resource "aws_ecr_repository" "app" {
  count                = var.enable_ecr ? 1 : 0
  name                 = "devflow/${var.team}/${var.project}/${var.environment}"
  image_tag_mutability = "IMMUTABLE"
  force_delete         = !local.production
  tags                 = local.tags

  image_scanning_configuration {
    scan_on_push = true
  }

  encryption_configuration {
    encryption_type = "AES256"
  }
}

resource "aws_ecr_lifecycle_policy" "app" {
  count      = var.enable_ecr ? 1 : 0
  repository = aws_ecr_repository.app[0].name
  policy = jsonencode({
    rules = [{
      rulePriority = 1
      description  = "Keep the last 30 images"
      selection    = { tagStatus = "any", countType = "imageCountMoreThan", countNumber = 30 }
      action       = { type = "expire" }
    }]
  })
}

output "hostname" {
  value = aws_route53_record.app.fqdn
}

output "app_security_group_id" {
  value = aws_security_group.app.id
}

output "database_endpoint" {
  value = local.create_db ? aws_db_instance.this[0].address : null
}

output "database_secret_arn" {
  value = local.create_db ? aws_db_instance.this[0].master_user_secret[0].secret_arn : null
}

output "image_repository_url" {
  value = var.enable_ecr ? aws_ecr_repository.app[0].repository_url : ""
}
