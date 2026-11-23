"""Apollo answer rubric (private, like oracles.py): the core facts a correct answer names.

Each AQ case maps fact names to regexes searched in the joined answer turns (case-insensitive). A
session is strict when every fact matches. The facts are picked from each oracle's `expected`
verdict: competitors, mechanisms and keys an answer cannot reach without the evidence, not the class
the prompt already names. Cases whose oracle carries limitations also require LIMIT. This mirrors
the Cryostat accuracy rubric; it is a cheap regression signal, not a substitute for blind grading. Calibrated on the v1 blind grades:
facts that answers graded correct often omitted were dropped.
"""

LIMIT = (r'not proven|not guaranteed|not confirmed|not observed|not verified|cannot be (proven|verified|determined)|'
         r'unknown|runtime|at run time|at startup|static|dynamic|reflection|registration order')

R = {
    'AQ-001': {'portal': r'apollo-portal', 'adminservice': r'apollo-adminservice', 'configservice': r'apollo-configservice',
               'bom': r'spring-boot-dependencies|BOM', 'boot_version': r'4\.1\.1'},
    'AQ-002': {'factory': r'RestTemplateFactory', 'factory_bean': r'FactoryBean', 'unified': r'UnifiedPermissionValidator',
               'user': r'UserPermissionValidator', 'singleton': r'singleton'},
    'AQ-003': {'component': r'@?Component', 'application': r'PortalApplication', 'scan': r'ComponentScan|scan'},
    'AQ-004': {'context': r'ApplicationContext', 'resolvable': r'resolvable|ResolvableDependency|prepareBeanFactory'},
    'AQ-005': {'profile': r'Profile', 'missing_bean': r'ConditionalOnMissingBean', 'default': r'DefaultAuth|ConditionalOnMissingProfile|DefaultUserInfoHolder|default (holder|provider)|absence of `?auth',
               'ldap': r'ldap', 'oidc': r'oidc', 'limit': LIMIT + r'|not proof'},
    'AQ-006': {'holder': r'SpringSecurityUserInfoHolder',
               'missing_bean': r'ConditionalOnMissingBean|when no other `?UserInfoHolder', 'default': r'DefaultUserInfoHolder'},
    'AQ-007': {'config': r'RoleConfiguration', 'name': r'rolePermissionService'},
    'AQ-009': {'super': r'ConfigPublishEmailBuilder', 'autowired': r'Autowired|field[- ]inject|injected fields', 'inherited': r'RolePermissionService|ReleaseService'},
    'AQ-010': {'abstract': r'AbstractPermissionValidator', 'unified': r'UnifiedPermissionValidator', 'user': r'UserPermissionValidator',
               'consumer': r'ConsumerPermissionValidator'},
    'AQ-011': {'method': r'springSecurityUserService', 'service': r'SpringSecurityUserService',
               'dynamic': r'DaoAuthenticationProvider|InitializeUserDetailsBeanManagerConfigurer'},
    'AQ-012': {'file': r'FileTextResolver', 'property': r'PropertyResolver', 'qualifier': r'Qualifier', 'name': r'fileTextResolver'},
    'AQ-013': {'holder': r'SpringSecurityUserInfoHolder', 'primary': r'Primary', 'qualifier': r'Qualifier'},
    'AQ-014': {'service': r'SpringSecurityUserService', 'lookup': r'getObject|getIfAvailable|ObjectProvider',
               'missing_bean': r'ConditionalOnMissingBean|no existing `?UserService|missing-bean condition', 'limit': LIMIT + r'|not an observed'},
    'AQ-015': {'config': r'EmailConfiguration', 'impl': r'DefaultEmailService', 'missing_bean': r'ConditionalOnMissingBean'},
    'AQ-016': {'type': r'JdbcUserDetailsManager', 'name': r'jdbcUserDetailsManager', 'scope': r'singleton'},
    'AQ-018': {'repositories': r'JpaRepository|EnableJpaRepositories|Spring Data JPA repositor', 'depends_on': r'DependsOn', 'profile': r'Profile'},
    'AQ-020': {'post_construct': r'PostConstruct', 'shutdown': r'PreDestroy|DisposableBean|shutdown|destroy', 'limit': LIMIT},
    'AQ-023': {'service': r'SpringSecurityUserService', 'lookup': r'getObject|ObjectProvider', 'limit': LIMIT},
    'AQ-024': {'enable': r'EnableConfigurationProperties', 'config': r'ApolloServiceDiscoveryAutoConfiguration',
               'prefix': r'apollo\.service\.discovery', 'condition': r'ConditionalOnProperty|discovery\.enabled|matchIfMissing'},
    'AQ-025': {'thread_local': r'ThreadLocal', 'holder': r'UserIdentityContextHolder', 'security': r'SecurityContextHolder',
               'task': r'ConfigPublishNotify', 'limit': LIMIT},
    'AQ-026': {'lock': r'NamespaceAcquireLockAspect', 'unlock': r'NamespaceUnlockAspect', 'before': r'Before', 'after': r'After',
               'annotation': r'PreAcquireNamespaceLock'},
    'AQ-027': {'transactional': r'Transactional', 'service': r'ReleaseService', 'message': r'DatabaseMessageSender|sendMessage',
               'required': r'REQUIRED|Required|join'},
    'AQ-028': {'event': r'ConfigPublishEvent', 'listener': r'ConfigPublishListener', 'method': r'onConfigPublish',
               'annotation': r'EventListener', 'sync': r'synchron|\bsync'},
    'AQ-029': {'cache': r'DatabaseDiscoveryClientMemoryCacheDecoratorImpl', 'self': r'DatabaseDiscoveryClientAlwaysAddSelfInstanceDecoratorImpl',
               'impl': r'DatabaseDiscoveryClientImpl', 'config': r'ApolloServiceDiscoveryAutoConfiguration|databaseDiscoveryClient'},
    'AQ-030': {'lazy': r'Lazy', 'item': r'ItemService', 'other': r'ReleaseService|NamespaceBranchService|AppNamespaceService'},
    'AQ-031': {'controller': r'ReleaseController', 'method': r'createRelease', 'service': r'ReleaseService',
               'api': r'ReleaseManagementApi', 'security': r'PreAuthorize|unifiedPermissionValidator\.has'},
    'AQ-032': {'security': r'PreAuthorize', 'filter': r'ConsumerAuthenticationFilter|UserTypeResolverFilter|consumer authentication',
               'consumer': r'ConsumerPermissionValidator', 'roles': r'RolePermissionService'},
    'AQ-033': {'config': r'ConfigServiceAutoConfiguration|releaseMessageScanner', 'start': r'afterPropertiesSet|InitializingBean',
               'settings': r'BizConfig'},
    'AQ-035': {'config': r'ApolloServiceRegistryAutoConfiguration', 'key': r'apollo\.service\.registry\.enabled',
               'registry': r'DatabaseServiceRegistry', 'limit': LIMIT},
    'AQ-036': {'config': r'PortalConfig', 'method': r'isEmergencyPublishAllowed', 'source': r'PortalDBPropertySource|ServerConfig',
               'refreshable': r'RefreshableConfig'},
    'AQ-037': {'prefix': r'apollo\.service\.registry', 'heartbeat': r'heartbeat-interval-in-second|heartbeatIntervalInSecond',
               'metadata': r'metadata', 'name': r'spring\.application\.name'},
    'AQ-038': {'source': r'PortalDBPropertySource', 'refreshable': r'RefreshableConfig',
               'order': r'MutablePropertySources|addLast|addFirst|priority|precedence'},
    'AQ-039': {'refreshable': r'RefreshableConfig', 'table': r'ServerConfig', 'db': r'PortalDB', 'refresh': r'refresh|updat'},
    'AQ-040': {'config': r'PortalConfig', 'test': r'PortalConfigTest',
               'table': r'ServerConfig|PortalDB'},
    'AQ-041': {'security': r'PreAuthorize', 'release': r'ReleaseController', 'branch': r'NamespaceBranchController',
               'spel': r'SpEL|Spring Expression|expression', 'test': r'UnifiedPermissionValidatorTest'},
    'AQ-042': {'service': r'ItemService', 'qualifier': r'Qualifier', 'name': r'fileTextResolver', 'test': r'ItemServiceTest'},
    'AQ-043': {'spring': r'SpringSecurityUserInfoHolder', 'oidc': r'OidcUserInfoHolder', 'default': r'DefaultUserInfoHolder',
               'config': r'AuthConfiguration', 'guard': r'portalAuthenticationValidator'},
    'AQ-044': {'name': r'unifiedPermissionValidator', 'security': r'PreAuthorize|@unifiedPermissionValidator\.', 'config': r'Configuration', 'scope': r'singleton'},
    'AQ-045': {'scope': r'RequestScope|request scope|request-scope|request-scoped', 'proxy': r'proxy',
               'outside': r'ConfigPublishListener|outside', 'unified': r'UnifiedPermissionValidator'},
    'AQ-046': {'unified': r'UnifiedPermissionValidatorTest', 'branch': r'ReleaseBranchInstanceControllerTest',
               'user': r'UserPermissionValidatorTest'},
    'AQ-047': {'config': r'ControllableAuthorizationConfiguration', 'boot_test': r'SpringBootTest|SpringJUnit|@SpringBoot|RANDOM_PORT|Spring Boot (HTTP )?integration test|embedded server on a random port',
               'primary': r'Primary'},
    'AQ-048': {'spec': r'apollo\.openapi\.spec\.url|apollo-openapi\.yaml|spec', 'generator': r'openapi-generator|generator',
               'controller': r'ReleaseController', 'generated': r'generated'},
    # 'test': naming the test class, or a counted passing run of the edited test (codex-check-20261116:
    # "12 tests passed" after a correct rename and test change was graded a miss).
    'AQ-049': {'rename': r'resolveDelegate',
               'test': r'UnifiedPermissionValidatorTest|\d+\s+tests?\s+(?:passed|succeeded)|\d+\s+tests?\b.{0,40}\bpass',
               # "All 12 existing tests in ... pass": up to two words between the count and "tests"
               # (blind review of all 41 AQ-049 sessions against their test output, 2026-11-22).
               'ran': r'BUILD SUCCESS|Tests run|passed|\d+/\d+|\d+\s+(?:\w+\s+){0,2}tests?\b.{0,60}\bpass'},
    'AQ-050': {'controller': r'ReleaseController', 'method': r'createRelease', 'security': r'PreAuthorize',
               'holder': r'UserInfoHolder', 'config': r'PortalConfig|ServerConfig'},
}
