CREATE TABLE `ks_installation` (
  `installation` varchar(120) COLLATE ascii_bin NOT NULL,
  PRIMARY KEY (`installation`)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

CREATE TABLE `ks_state` (
  `installation` varchar(120) COLLATE ascii_bin NOT NULL,
  `state_key` varchar(190) COLLATE ascii_bin NOT NULL,
  `revision` bigint NOT NULL,
  `payload` mediumblob NOT NULL,
  PRIMARY KEY (`installation`,`state_key`),
  CONSTRAINT `ks_state_ibfk_1` FOREIGN KEY (`installation`) REFERENCES `ks_installation` (`installation`),
  CONSTRAINT `ks_state_chk_1` CHECK ((`revision` > 0))
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

CREATE TABLE `ks_admin_session` (
  `installation` varchar(120) COLLATE ascii_bin NOT NULL,
  `digest` binary(32) NOT NULL,
  `username` varchar(64) COLLATE ascii_bin NOT NULL,
  `user_version` int NOT NULL,
  `role_version` int NOT NULL,
  `expires` datetime(6) NOT NULL,
  PRIMARY KEY (`installation`,`digest`),
  KEY `installation` (`installation`,`expires`),
  CONSTRAINT `ks_admin_session_ibfk_1` FOREIGN KEY (`installation`) REFERENCES `ks_installation` (`installation`)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

CREATE TABLE `ks_admin_attempt` (
  `seq` bigint NOT NULL AUTO_INCREMENT,
  `installation` varchar(120) COLLATE ascii_bin NOT NULL,
  `account_digest` binary(32) NOT NULL,
  `attempted` datetime(6) NOT NULL,
  PRIMARY KEY (`seq`),
  KEY `installation` (`installation`,`account_digest`),
  KEY `installation_2` (`installation`,`attempted`),
  CONSTRAINT `ks_admin_attempt_ibfk_1` FOREIGN KEY (`installation`) REFERENCES `ks_installation` (`installation`)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

CREATE TABLE `kq_environment` (
  `env` varchar(120) COLLATE ascii_bin NOT NULL,
  `version` int unsigned NOT NULL,
  `capacity` int unsigned NOT NULL,
  PRIMARY KEY (`env`)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

CREATE TABLE `kq_quota` (
  `env` varchar(120) COLLATE ascii_bin NOT NULL,
  `app` varchar(120) COLLATE ascii_bin NOT NULL,
  `slots` int unsigned NOT NULL,
  `used` int unsigned NOT NULL DEFAULT '0',
  PRIMARY KEY (`env`,`app`),
  CONSTRAINT `kq_quota_ibfk_1` FOREIGN KEY (`env`) REFERENCES `kq_environment` (`env`),
  CONSTRAINT `kq_quota_chk_1` CHECK ((`used` <= `slots`))
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

CREATE TABLE `kq_batch` (
  `id` char(36) COLLATE ascii_bin NOT NULL,
  `app` varchar(120) COLLATE ascii_bin NOT NULL,
  `project` varchar(120) COLLATE ascii_bin NOT NULL,
  `request_key` varchar(120) COLLATE ascii_bin NOT NULL,
  `payload` mediumtext CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `app` (`app`,`project`,`request_key`)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

CREATE TABLE `kq_task` (
  `seq` bigint NOT NULL AUTO_INCREMENT,
  `id` char(36) COLLATE ascii_bin NOT NULL,
  `attempt` char(36) COLLATE ascii_bin NOT NULL,
  `batch` char(36) COLLATE ascii_bin NOT NULL,
  `env` varchar(120) COLLATE ascii_bin NOT NULL,
  `app` varchar(120) COLLATE ascii_bin NOT NULL,
  `snapshot` mediumtext CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
  `result` mediumtext CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci,
  `status` varchar(24) COLLATE ascii_bin NOT NULL,
  `cancelled` tinyint(1) NOT NULL DEFAULT '0',
  `owner` varchar(120) COLLATE ascii_bin DEFAULT NULL,
  `epoch` bigint NOT NULL DEFAULT '0',
  `expires` datetime(6) DEFAULT NULL,
  `created` datetime(6) NOT NULL,
  `started` datetime(6) DEFAULT NULL,
  `finished` datetime(6) DEFAULT NULL,
  PRIMARY KEY (`seq`),
  UNIQUE KEY `id` (`id`),
  UNIQUE KEY `attempt` (`attempt`),
  KEY `status` (`status`,`seq`),
  KEY `status_2` (`status`,`expires`),
  KEY `batch` (`batch`,`seq`),
  KEY `env` (`env`,`app`),
  CONSTRAINT `kq_task_ibfk_1` FOREIGN KEY (`batch`) REFERENCES `kq_batch` (`id`),
  CONSTRAINT `kq_task_ibfk_2` FOREIGN KEY (`env`, `app`) REFERENCES `kq_quota` (`env`, `app`)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

CREATE TABLE `kq_event` (
  `seq` bigint NOT NULL AUTO_INCREMENT,
  `task` char(36) COLLATE ascii_bin NOT NULL,
  `epoch` bigint NOT NULL,
  `kind` varchar(32) COLLATE ascii_bin NOT NULL,
  `happened` datetime(6) NOT NULL,
  PRIMARY KEY (`seq`),
  KEY `task` (`task`,`seq`),
  CONSTRAINT `kq_event_ibfk_1` FOREIGN KEY (`task`) REFERENCES `kq_task` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;
