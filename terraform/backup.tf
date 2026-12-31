
resource "aws_s3_bucket" "backup_bucket" {
  bucket = "backups.video-downloader.ruchij.com"
}


resource "aws_s3_bucket_lifecycle_configuration" "backup_bucket_lifecycle" {
  bucket = aws_s3_bucket.backup_bucket.id

  rule {
    id = "expiration"

    expiration {
      days = 90
    }

    status = "Enabled"
  }
}

locals {
  backup_namespaces = {
    production  = "video-downloader-back-end"
    staging     = "video-downloader-back-end-staging"
    development = "video-downloader-back-end-*"
  }
}

resource "aws_iam_role" "backup_creator" {
  for_each = local.backup_namespaces
  name     = "video-downloader-db-backup-${each.key}"

  assume_role_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect = "Allow"
      Principal = {
        Federated = "arn:aws:iam::${data.aws_caller_identity.current.account_id}:oidc-provider/${local.home_oidc_issuer}"
      }
      Action = "sts:AssumeRoleWithWebIdentity"
      Condition = merge({
        StringEquals = { "${local.home_oidc_issuer}:aud" = "sts.amazonaws.com" }
        StringLike   = { "${local.home_oidc_issuer}:sub" = "system:serviceaccount:${each.value}:db-backup" }
        }, each.key == "development" ? {
        StringNotEquals = {
          "${local.home_oidc_issuer}:sub" = "system:serviceaccount:${local.backup_namespaces.staging}:db-backup"
        }
      } : {})
    }]
  })
}

resource "aws_iam_role_policy" "backup_creator" {
  for_each = local.backup_namespaces
  name     = "upload-database-backups"
  role     = aws_iam_role.backup_creator[each.key].name

  policy = jsonencode({
    Version = "2012-10-17"
    Statement = concat([{
      Effect   = "Allow"
      Action   = "s3:PutObject"
      Resource = "${aws_s3_bucket.backup_bucket.arn}/${each.value}/*"
      }], each.key == "development" ? [{
      # Staging also matches the branch namespace wildcard.
      Effect   = "Deny"
      Action   = "s3:PutObject"
      Resource = "${aws_s3_bucket.backup_bucket.arn}/${local.backup_namespaces.staging}/*"
    }] : [])
  })
}

resource "aws_ssm_parameter" "backup_role_arn" {
  for_each = aws_iam_role.backup_creator
  name     = "/video-downloader/${each.key}/db-backup/role-arn"
  type     = "String"
  value    = each.value.arn
}
